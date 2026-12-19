package files

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path"
	"slices"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

type entry struct {
	Name        string `json:"name"`
	Path        string `json:"path"`
	Type        string `json:"type"`
	Size        int64  `json:"size_bytes"`
	Modified    int64  `json:"modified_ms"`
	Permissions string `json:"permissions"`
}

type listing struct {
	Directory entry   `json:"directory"`
	Entries   []entry `json:"entries"`
	Next      *string `json:"next_cursor"`
	Writable  bool    `json:"writable"`
}

// Never fall back to textual path checks or open(2) on older kernels.
func openScoped(base int, relative string, flags uint64) (int, error) {
	if relative == "" {
		relative = "."
	}
	fd, err := unix.Openat2(base, relative, &unix.OpenHow{
		Flags:   flags | unix.O_CLOEXEC,
		Resolve: unix.RESOLVE_BENEATH | unix.RESOLVE_NO_SYMLINKS | unix.RESOLVE_NO_XDEV,
	})
	if err != nil {
		return -1, err
	}
	// A nested Btrfs subvolume can have a distinct device number without
	// being a separate VFS mount.
	var parent, target unix.Stat_t
	if unix.Fstat(base, &parent) != nil || unix.Fstat(fd, &target) != nil || parent.Dev != target.Dev {
		unix.Close(fd)
		return -1, unix.EXDEV
	}
	return fd, nil
}

func openDir(base int, relative string) (int, error) {
	fd, err := openScoped(base, relative, unix.O_DIRECTORY|unix.O_RDONLY)
	if err != nil {
		return -1, err
	}
	if err := unix.Faccessat2(fd, "", unix.X_OK|unix.R_OK, unix.AT_EMPTY_PATH|unix.AT_EACCESS); err != nil {
		unix.Close(fd)
		return -1, err
	}
	return fd, nil
}

func canWrite(fd int) bool {
	return unix.Faccessat2(fd, "", unix.W_OK|unix.X_OK, unix.AT_EMPTY_PATH|unix.AT_EACCESS) == nil
}

func metadata(base int, relative, rootName string) (entry, error) {
	// O_PATH never reads contents or opens a FIFO or device for I/O.
	fd, err := openScoped(base, relative, unix.O_PATH)
	if err != nil {
		return entry{}, err
	}
	defer unix.Close(fd)
	var st unix.Stat_t
	if err := unix.Fstat(fd, &st); err != nil {
		return entry{}, err
	}
	e := entry{Name: path.Base(relative), Path: relative, Permissions: fmt.Sprintf("%03o", st.Mode&07777),
		Modified: time.Unix(st.Mtim.Sec, st.Mtim.Nsec).UnixMilli()}
	if relative == "" {
		e.Name = rootName
	}
	switch st.Mode & unix.S_IFMT {
	case unix.S_IFREG:
		e.Type, e.Size = "file", st.Size
	case unix.S_IFDIR:
		e.Type = "directory"
	default:
		return entry{}, unix.ENOENT
	}
	return e, nil
}

const (
	maxChildren = 10000
	pageSize    = 100
)

func (r *root) list(ctx context.Context, q request) (listing, error) {
	fd, err := openDir(r.fd, q.Path)
	if err != nil {
		return listing{}, err
	}
	dir := os.NewFile(uintptr(fd), "directory")
	defer dir.Close()
	out := listing{Entries: []entry{}, Writable: !r.ReadOnly && canWrite(fd)}
	out.Directory, err = metadata(fd, "", r.Name)
	if err != nil {
		return listing{}, err
	}
	out.Directory.Path = q.Path
	if q.Path != "" {
		out.Directory.Name = path.Base(q.Path)
	}
	var entries []entry
	count := 0
	for {
		if err := ctx.Err(); err != nil {
			return listing{}, err
		}
		names, err := dir.Readdirnames(128)
		if err != nil && err != io.EOF {
			return listing{}, err
		}
		count += len(names)
		if count > maxChildren {
			return listing{}, tooLarge
		}
		for _, name := range names {
			if !validName(name) || (!q.Hidden && strings.HasPrefix(name, ".")) || len(path.Join(q.Path, name)) > 2048 {
				continue
			}
			e, err := metadata(fd, name, "")
			switch err {
			case unix.ELOOP, unix.EXDEV, unix.ENOENT, unix.EACCES, unix.EPERM:
				continue
			case nil:
				entries = append(entries, e)
			default:
				return listing{}, err
			}
		}
		if err == io.EOF {
			break
		}
	}
	slices.SortFunc(entries, func(a, b entry) int {
		if a.Type != b.Type {
			return strings.Compare(a.Type, b.Type)
		}
		var order int
		switch q.Sort {
		case "modified":
			order = cmp.Compare(a.Modified, b.Modified)
		case "size":
			order = cmp.Compare(a.Size, b.Size)
		}
		if order == 0 {
			order = strings.Compare(strings.ToLower(a.Name), strings.ToLower(b.Name))
		}
		if order == 0 {
			order = strings.Compare(a.Name, b.Name)
		}
		if q.Descending {
			return -order
		}
		return order
	})
	return paginate(out, entries, q, r.mountID)
}

// Bind the cursor to the exact sorted metadata and filters. A changed
// directory cannot silently shift rows between pages. No server cursor state.
func paginate(out listing, entries []entry, q request, mountID uint64) (listing, error) {
	h := sha256.New()
	fmt.Fprintf(h, "%d\x00%s\x00%s\x00%s\x00%t\x00%t\x00", mountID, q.LocationID, q.Path, q.Sort, q.Descending, q.Hidden)
	enc := json.NewEncoder(h)
	_ = enc.Encode(out.Directory)
	for _, e := range entries {
		_ = enc.Encode(e)
	}
	digest := h.Sum(nil)
	offset := 0
	if q.Cursor != "" {
		raw, err := base64.RawURLEncoding.Strict().DecodeString(q.Cursor)
		if err != nil || len(raw) != sha256.Size+4 {
			return listing{}, invalidQuery
		}
		if !slices.Equal(raw[4:], digest) {
			return listing{}, changed
		}
		offset = int(binary.BigEndian.Uint32(raw))
		if offset <= 0 || offset >= len(entries) {
			return listing{}, invalidQuery
		}
	}
	payload := 0
	for offset < len(entries) && len(out.Entries) < pageSize {
		e := entries[offset]
		e.Path = path.Join(q.Path, e.Name)
		encoded, _ := json.Marshal(e)
		payload += len(encoded) + 1
		if payload > 448*1024 {
			break
		}
		out.Entries = append(out.Entries, e)
		offset++
	}
	if offset < len(entries) {
		raw := binary.BigEndian.AppendUint32(nil, uint32(offset))
		next := base64.RawURLEncoding.EncodeToString(append(raw, digest...))
		out.Next = &next
	}
	return out, nil
}

func (s *Service) mutate(r *root, q request, rename bool) (entry, error) {
	if r.ReadOnly {
		return entry{}, readOnly
	}
	parent, old := q.Path, ""
	if rename {
		if q.Path == "" {
			return entry{}, invalidPath
		}
		parent, old = path.Split(q.Path)
		parent = strings.TrimSuffix(parent, "/")
	}
	dest := path.Join(parent, q.Name)
	if len(dest) > 2048 {
		return entry{}, invalidPath
	}
	fd, err := openDir(r.fd, parent)
	if err != nil {
		return entry{}, err
	}
	defer unix.Close(fd)
	if !canWrite(fd) {
		return entry{}, unix.EACCES
	}

	// Re-read mountinfo and revalidate the mount ID, UUID and scope directly
	// before writing. Only act on the pinned parent, never the mount pathname.
	_, current, err := s.discover(r.ID)
	if err != nil {
		return entry{}, err
	}
	defer unix.Close(current.fd)
	if current.mountID != r.mountID {
		return entry{}, unavailable
	}
	if current.ReadOnly {
		return entry{}, readOnly
	}
	recheck, err := openDir(current.fd, parent)
	if err != nil {
		return entry{}, err
	}
	defer unix.Close(recheck)
	var a, b unix.Stat_t
	if unix.Fstat(fd, &a) != nil || unix.Fstat(recheck, &b) != nil || a.Dev != b.Dev || a.Ino != b.Ino {
		return entry{}, changed
	}
	if rename {
		if _, err = metadata(fd, old, ""); err != nil {
			return entry{}, err
		}
		err = unix.Renameat2(fd, old, fd, q.Name, unix.RENAME_NOREPLACE)
	} else {
		err = unix.Mkdirat(fd, q.Name, 0700)
	}
	if err != nil {
		return entry{}, err
	}
	e, err := metadata(fd, q.Name, "")
	e.Path = dest
	return e, err
}
