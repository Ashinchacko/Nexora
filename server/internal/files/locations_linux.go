// Package files exposes metadata and narrowly scoped directory operations for
// approved local mounts. Authentication belongs to the enclosing API router.
package files

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"os"
	"path"
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"
	"unsafe"

	"golang.org/x/sys/unix"
	"nexora/server/internal/cpu"
)

type RootConfig struct {
	MountPath string `json:"mount_path"`
	Path      string `json:"path,omitempty"`
	Name      string `json:"name,omitempty"`
	Writable  bool   `json:"writable,omitempty"`
	UUID      string `json:"uuid,omitempty"`
	Subvolume string `json:"subvolume,omitempty"`
}

type Service struct {
	roots     []RootConfig
	storage   func() []cpu.StorageDevice
	mounts    func() ([]cpu.StorageMount, error)
	uuid      func(int, string, bool) string
	openMount func(string) (int, error)
	scans     chan struct{}
}

var uuidPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

func New(roots []RootConfig, storage func() []cpu.StorageDevice) (*Service, error) {
	if roots == nil {
		roots = []RootConfig{{MountPath: "/Storage/main", Subvolume: "/main_pool"}, {MountPath: "/Storage/secondary"}}
	}
	if storage == nil || len(roots) > 32 {
		return nil, errors.New("invalid Files configuration")
	}
	s := &Service{roots: slices.Clone(roots), storage: storage, mounts: readMounts, uuid: filesystemUUID, openMount: openMount, scans: make(chan struct{}, 4)}
	seen := make(map[string]bool)
	for i := range s.roots {
		c := &s.roots[i]
		c.UUID = strings.ToLower(c.UUID)
		scope := path.Join(c.MountPath, c.Path)
		if !validAbsolute(c.MountPath) || !validPath(c.Path) || !allowedScope(*c, scope) ||
			(c.Name != "" && !validName(c.Name)) || seen[scope] ||
			(c.Writable && (c.UUID == "" || c.Path != "")) || (c.UUID != "" && (!uuidPattern.MatchString(c.UUID) || c.UUID == "00000000-0000-0000-0000-000000000000")) ||
			(c.Subvolume != "" && !validAbsolute(c.Subvolume)) {
			return nil, fmt.Errorf("invalid Files root at index %d", i)
		}
		seen[scope] = true
	}
	return s, nil
}

func validAbsolute(p string) bool {
	return strings.HasPrefix(p, "/") && validPath(p[1:])
}

func validPath(p string) bool {
	if p == "" {
		return true
	}
	if len(p) > 2048 {
		return false
	}
	for name := range strings.SplitSeq(p, "/") {
		if !validName(name) {
			return false
		}
	}
	return true
}

var sensitiveWord = regexp.MustCompile(`(^|[._ -])(credentials?|passwords?|secrets?|tokens?|private[._ -]?key)([._ -]|$)`)

func validName(name string) bool {
	if name == "" || name == "." || name == ".." || len(name) > 255 || strings.TrimSpace(name) != name ||
		!utf8.ValidString(name) || strings.ContainsAny(name, "/\\\uFFFD") || strings.IndexFunc(name, unicode.IsControl) >= 0 {
		return false
	}
	lower := strings.ToLower(name)
	switch lower {
	case ".ssh", ".aws", ".gnupg", ".netrc", ".pki", ".kube", ".docker", ".password-store",
		"nexora", ".nexora", "nexora-data", "netbird", ".netbird", "shadow", "gshadow", "passwd",
		"authorized_keys", "id_rsa", "id_ecdsa", "id_dsa", "id_ed25519":
		return false
	}
	// Names are the only signal available here. Never open a file to classify it.
	if strings.HasPrefix(lower, ".env.") || strings.HasSuffix(lower, ".env") || sensitiveWord.MatchString(lower) {
		return false
	}
	for _, suffix := range []string{"-wal", "-shm", "-journal"} {
		lower = strings.TrimSuffix(lower, suffix)
	}
	switch path.Ext(lower) {
	case ".key", ".pem", ".crt", ".cer", ".der", ".p12", ".pfx", ".pkcs12", ".jks", ".keystore", ".kdbx",
		".db", ".db3", ".sqlite", ".sqlite3", ".mdb", ".accdb":
		return false
	}
	return true
}

func dataMount(mount string) bool {
	for _, prefix := range []string{"/Storage/", "/mnt/", "/media/", "/run/media/", "/srv/", "/data/"} {
		if strings.HasPrefix(mount, prefix) || mount == strings.TrimSuffix(prefix, "/") {
			return true
		}
	}
	return false
}

func allowedScope(c RootConfig, scope string) bool {
	if dataMount(c.MountPath) {
		return true
	}
	// A system mount may expose specific, explicitly requested subtrees only.
	if c.Writable {
		return false
	}
	return strings.HasPrefix(scope, "/home/") || scope == "/var/log" || strings.HasPrefix(scope, "/var/log/") ||
		strings.HasPrefix(scope, "/etc/nginx/") || scope == "/etc/nginx" ||
		strings.HasPrefix(scope, "/etc/httpd/") || scope == "/etc/httpd"
}

func readMounts() ([]cpu.StorageMount, error) {
	data, err := os.ReadFile("/proc/self/mountinfo")
	if err != nil {
		return nil, err
	}
	return cpu.ParseStorageMounts(string(data)), nil
}

// These Linux UAPI requests are absent from x/sys/unix. Query the opened
// filesystem itself, never a mutable device path or a cached udev property.
// Unsupported ioctls fail closed for any location pinned to a UUID.
func filesystemUUID(fd int, kind string, writable bool) string {
	var data [1024]byte
	request, offset := uintptr(0x80111500), 1 // FS_IOC_GETFSUUID, struct fsuuid2
	if kind == "btrfs" {
		// A bind mount of a directory can also have a matching mountinfo
		// root path. Only an actual subvolume root has object ID 256.
		var st unix.Stat_t
		if writable && (unix.Fstat(fd, &st) != nil || st.Ino != 256) {
			return ""
		}
		request, offset = 0x8400941f, 16 // BTRFS_IOC_FS_INFO, fsid[16]
	}
	_, _, errno := unix.Syscall(unix.SYS_IOCTL, uintptr(fd), request, uintptr(unsafe.Pointer(&data[0])))
	if errno != 0 || (kind != "btrfs" && data[0] != 16) {
		return ""
	}
	id := data[offset : offset+16]
	return fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
}

type location struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	MountPath  string `json:"mount_path"`
	FSType     string `json:"fs_type"`
	UsedBytes  int64  `json:"used_bytes"`
	TotalBytes int64  `json:"total_bytes"`
	RAID       string `json:"raid"`
	ReadOnly   bool   `json:"read_only"`
	System     bool   `json:"system"`
}

type root struct {
	location
	mountID uint64
	fd      int
}

type quickAccess struct {
	Label      string `json:"label"`
	LocationID string `json:"location_id"`
	Path       string `json:"path"`
}

type inventory struct {
	Locations   []location    `json:"locations"`
	QuickAccess []quickAccess `json:"quick_access"`
	Overview    overview      `json:"storage_overview"`
}

type overview struct {
	Mounts []overviewMount `json:"mounts"`
	Drives []overviewDrive `json:"drives"`
}

type overviewMount struct {
	Path       string `json:"path"`
	Type       string `json:"fs_type"`
	TotalBytes *int64 `json:"total_bytes"`
	UsedBytes  *int64 `json:"used_bytes"`
}

type overviewPartition struct {
	Name   string   `json:"name"`
	Mounts []string `json:"mounts"`
}

type overviewDrive struct {
	Name       string              `json:"name"`
	Model      string              `json:"model"`
	Size       *int64              `json:"size_bytes"`
	Mounts     []string            `json:"mounts"`
	Partitions []overviewPartition `json:"partitions"`
}

// A discovered block device or mount is information, never an authorization.
// Only Locations can be supplied to the directory, info and mutation routes.
func storageOverview(devices []cpu.StorageDevice, mounts map[string]cpu.StorageMount) overview {
	result := overview{Mounts: []overviewMount{}, Drives: []overviewDrive{}}
	byDevice := make(map[string][]string)
	for _, m := range mounts {
		visible := m.Path == "/" || m.Path == "/home" || m.Path == "/boot" || m.Path == "/boot/efi" || dataMount(m.Path)
		if visible && m.ID != 0 && strings.HasPrefix(m.Source, "/dev/") {
			name := path.Base(m.Source)
			byDevice[name] = append(byDevice[name], m.Path)
		}
	}
	for _, paths := range byDevice {
		slices.Sort(paths)
	}
	for _, name := range []string{"/", "/home", "/boot", "/boot/efi"} {
		if m := mounts[name]; m.ID != 0 {
			result.Mounts = append(result.Mounts, overviewMount{Path: name, Type: m.Type})
		}
	}
	for _, device := range devices {
		for _, fs := range device.Filesystems {
			for i, m := range result.Mounts {
				if fs.MountIDs[m.Path] == mounts[m.Path].ID {
					result.Mounts[i].TotalBytes, result.Mounts[i].UsedBytes = fs.TotalBytes, fs.UsedBytes
				}
			}
		}
		if device.Name == "" || device.Kind == "Logical" || device.Kind == "RAID" {
			continue
		}
		drive := overviewDrive{Name: device.Name, Model: device.Model, Size: device.CapacityBytes,
			Mounts: append([]string{}, byDevice[device.Name]...), Partitions: []overviewPartition{}}
		for _, name := range device.Partitions {
			drive.Partitions = append(drive.Partitions, overviewPartition{Name: name, Mounts: append([]string{}, byDevice[name]...)})
		}
		result.Drives = append(result.Drives, drive)
	}
	return result
}

func (inv *inventory) add(r root) {
	inv.Locations = append(inv.Locations, r.location)
	for _, label := range []string{"Home", "Documents", "Pictures", "Downloads", "Config", "Logs", "Media", "Backups"} {
		names := []string{label, strings.ToLower(label)}
		if label == "Pictures" {
			names = append(names, "Photos", "photos")
		}
		if slices.ContainsFunc(names, func(name string) bool { return strings.EqualFold(name, r.Name) }) {
			inv.QuickAccess = append(inv.QuickAccess, quickAccess{label, r.ID, ""})
			continue
		}
		for _, relative := range names {
			fd, err := openDir(r.fd, relative)
			if err == nil {
				unix.Close(fd)
				inv.QuickAccess = append(inv.QuickAccess, quickAccess{label, r.ID, relative})
				break
			}
		}
	}
}

// Match a fresh kernel mount record against the sampled storage topology.
// A disappeared mount never falls through to a directory on its parent.
func (s *Service) discover(id string) (inventory, *root, error) {
	inv := inventory{Locations: []location{}, QuickAccess: []quickAccess{}}
	mounts, err := s.mounts()
	if err != nil {
		return inv, nil, unavailable
	}
	byPath := make(map[string]cpu.StorageMount)
	for _, m := range mounts {
		if _, exists := byPath[m.Path]; exists {
			m.ID = 0
		} // stacked mounts are ambiguous
		byPath[m.Path] = m
	}
	devices := s.storage()
	if id == "" {
		inv.Overview = storageOverview(devices, byPath)
	}
	type scope struct {
		fs   *cpu.StorageFilesystem
		path string
	}
	seen := make(map[scope]bool)
	for _, cfg := range s.roots {
		m := byPath[cfg.MountPath]
		if m.ID == 0 || cfg.Subvolume != "" && (m.Type != "btrfs" || m.Root != cfg.Subvolume) ||
			m.Type != "btrfs" && m.Root != "/" && dataMount(m.Path) ||
			cfg.Writable && m.Type == "btrfs" && cfg.Subvolume == "" {
			continue
		}
		for _, d := range devices {
			for i := range d.Filesystems {
				fs := &d.Filesystems[i]
				key := scope{fs, cfg.Path}
				// Storage already groups Btrfs members, aliases and subvolumes.
				// Keep only the first usable data scope for each such pool.
				if m.Type == "btrfs" && dataMount(m.Path) {
					key.path = ""
				}
				if fs.Type != m.Type || fs.MountIDs[m.Path] != m.ID || seen[key] ||
					(dataMount(m.Path) && slices.Contains(fs.Mounts, "/")) {
					continue
				}
				r, err := s.openRoot(cfg, m, d, fs.Label)
				if err != nil {
					continue
				}
				seen[key] = true
				if id != "" {
					if r.ID == id {
						return inv, r, nil
					}
					unix.Close(r.fd)
					continue
				}
				inv.add(*r)
				unix.Close(r.fd)
			}
		}
	}
	if id != "" {
		return inv, nil, unavailable
	}
	return inv, nil, nil
}

func (s *Service) openRoot(cfg RootConfig, m cpu.StorageMount, d cpu.StorageDevice, label string) (*root, error) {
	base, err := s.openMount(m.Path)
	if err != nil {
		return nil, unavailable
	}
	defer unix.Close(base)
	var st unix.Statx_t
	if unix.Statx(base, "", unix.AT_EMPTY_PATH, unix.STATX_MNT_ID, &st) != nil ||
		st.Mask&unix.STATX_MNT_ID == 0 || st.Mnt_id != m.ID {
		return nil, unavailable
	}
	fd, err := openDir(base, cfg.Path)
	if err != nil {
		return nil, err
	}
	var stats unix.Statfs_t
	uuid := s.uuid(fd, m.Type, cfg.Writable)
	if (cfg.UUID != "" && cfg.UUID != uuid) || unix.Fstatfs(fd, &stats) != nil ||
		stats.Bsize <= 0 || stats.Blocks == 0 || stats.Blocks > math.MaxInt64/uint64(stats.Bsize) || stats.Bfree > stats.Blocks {
		unix.Close(fd)
		return nil, unavailable
	}
	// Verified UUIDs keep bookmarks stable across remounts. If the kernel
	// cannot supply one, prefer expiring a bookmark to retargeting it.
	identity := uuid
	if identity == "" || identity == "00000000-0000-0000-0000-000000000000" {
		identity = fmt.Sprintf("%s:%d", d.ID, m.ID)
	}
	hash := sha256.Sum256([]byte(strings.Join([]string{identity, m.Type, m.Root, m.Path, cfg.Path}, "\x00")))
	loc := location{ID: hex.EncodeToString(hash[:16]), Name: cfg.Name, MountPath: path.Join(m.Path, cfg.Path), FSType: m.Type, System: d.System || !dataMount(m.Path),
		TotalBytes: int64(stats.Blocks) * int64(stats.Bsize), UsedBytes: int64(stats.Blocks-stats.Bfree) * int64(stats.Bsize)}
	if loc.Name == "" && cfg.Path == "" && validName(label) {
		loc.Name = label
	}
	if loc.Name == "" {
		loc.Name = path.Base(loc.MountPath)
	}
	if d.RAID != nil {
		loc.RAID = d.RAID.Level
	}
	loc.ReadOnly = !cfg.Writable || loc.System || m.ReadOnly || stats.Flags&unix.ST_RDONLY != 0
	return &root{location: loc, mountID: m.ID, fd: fd}, nil
}

func openMount(name string) (int, error) {
	// Only this trusted configuration path may cross mounts. Its actual mount
	// ID is checked before resolving the configured subtree or user paths.
	return unix.Openat2(unix.AT_FDCWD, name, &unix.OpenHow{
		Flags: unix.O_PATH | unix.O_DIRECTORY | unix.O_CLOEXEC, Resolve: unix.RESOLVE_NO_SYMLINKS,
	})
}
