package files

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"golang.org/x/sys/unix"
	"nexora/server/internal/cpu"
)

const (
	testUUID  = "186382c3-8e46-4a20-9900-35b7caf13475"
	testMount = "/Storage/main"
)

type fixture struct {
	s       *Service
	dir, id string
	mounts  []cpu.StorageMount
	devices []cpu.StorageDevice
}

// Mount topology and UUID are synthetic. Real descriptor-relative Linux
// operations run only inside an automatically removed temporary directory.
func setup(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{dir: t.TempDir()}
	var st unix.Statx_t
	if err := unix.Statx(unix.AT_FDCWD, f.dir, 0, unix.STATX_MNT_ID, &st); err != nil {
		t.Fatal(err)
	}
	f.mounts = []cpu.StorageMount{{Path: testMount, Type: "btrfs", Root: "/main_pool", ID: st.Mnt_id}}
	f.devices = []cpu.StorageDevice{{ID: "pool", RAID: &cpu.StorageRAID{Level: "Btrfs RAID 1"}, Filesystems: []cpu.StorageFilesystem{{
		Label: "Pool", Type: "btrfs", Mounts: []string{testMount}, MountIDs: map[string]uint64{testMount: st.Mnt_id},
	}}}}
	var err error
	f.s, err = New([]RootConfig{{MountPath: testMount, Writable: true, Subvolume: "/main_pool", UUID: testUUID}}, func() []cpu.StorageDevice { return f.devices })
	if err != nil {
		t.Fatal(err)
	}
	f.s.openMount = func(string) (int, error) { return openMount(f.dir) }
	f.s.mounts = func() ([]cpu.StorageMount, error) { return f.mounts, nil }
	f.s.uuid = func(int, string, bool) string { return testUUID }
	inv := f.locations(t)
	if len(inv.Locations) != 1 {
		t.Fatalf("no fixture location: %+v", inv)
	}
	f.id = inv.Locations[0].ID
	return f
}

func (f *fixture) call(t *testing.T, method, route, body string, want int, code string, dest any) {
	t.Helper()
	r := httptest.NewRequest(method, "/api/v1/files/"+route, strings.NewReader(body))
	if method == "POST" {
		r.Header.Set("Content-Type", "application/json; charset=UTF-8")
	}
	w := httptest.NewRecorder()
	f.s.ServeHTTP(w, r)
	if w.Code != want || w.Body.Len() > 512*1024 {
		t.Fatalf("%s: status %d, size %d, want %d: %.200s", route, w.Code, w.Body.Len(), want, w.Body.String())
	}
	if code != "" && strings.TrimSpace(w.Body.String()) != fmt.Sprintf(`{"error":%q}`, code) {
		t.Fatalf("%s: %s", route, w.Body.String())
	}
	if dest != nil {
		if err := json.Unmarshal(w.Body.Bytes(), dest); err != nil {
			t.Fatal(err)
		}
	}
}

func (f *fixture) locations(t *testing.T) inventory {
	t.Helper()
	var inv inventory
	f.call(t, "GET", "locations", "", 200, "", &inv)
	if inv.Locations == nil || inv.QuickAccess == nil {
		t.Fatal("null collection")
	}
	return inv
}

func (f *fixture) query(route, relative string) string {
	return route + "?location_id=" + f.id + "&path=" + url.QueryEscape(relative)
}

func (f *fixture) post(t *testing.T, route, relative, name string, status int, code string) entry {
	t.Helper()
	payload, _ := json.Marshal(map[string]string{"location_id": f.id, "path": relative, "name": name})
	var response struct {
		Entry entry `json:"entry"`
	}
	f.call(t, "POST", route, string(payload), status, code, &response)
	return response.Entry
}

func (f *fixture) file(t *testing.T, relative, data string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(f.dir, relative), []byte(data), 0600); err != nil {
		t.Fatal(err)
	}
}

func TestLocationsPoolAliasesUSBAndShortcuts(t *testing.T) {
	f := setup(t)
	if err := os.Mkdir(filepath.Join(f.dir, "Photos"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("Photos", filepath.Join(f.dir, "Media")); err != nil {
		t.Fatal(err)
	}
	const alias, usb = "/mnt/other", "/media/USB Drive"
	id := f.mounts[0].ID
	f.mounts = append(f.mounts, cpu.ParseStorageMounts(fmt.Sprintf("%d 1 0:9 /other /mnt/other rw - btrfs /dev/sda rw\n%d 1 8:3 / /media/USB\\040Drive ro - ext4 /dev/sdc ro\n2 1 0:3 / /sys rw - sysfs sysfs rw\n", id, id))...)
	fs := &f.devices[0].Filesystems[0]
	fs.Mounts = append(fs.Mounts, alias)
	fs.MountIDs[alias] = id
	f.devices = append(f.devices, cpu.StorageDevice{Transport: "USB", Filesystems: []cpu.StorageFilesystem{{Type: "ext4", Mounts: []string{usb}, MountIDs: map[string]uint64{usb: id}}}})
	f.s.roots = append(f.s.roots, RootConfig{MountPath: alias, Path: "Photos"}, RootConfig{MountPath: usb, Name: "Home"})
	inv := f.locations(t)
	if len(inv.Locations) != 2 || len(inv.QuickAccess) != 3 {
		t.Fatal(inv)
	}
	pool, disk := inv.Locations[0], inv.Locations[1]
	if pool.Name != "Pool" || pool.ReadOnly || pool.RAID != "Btrfs RAID 1" || pool.TotalBytes <= 0 || pool.UsedBytes > pool.TotalBytes || disk.MountPath != usb || !disk.ReadOnly || disk.ID == pool.ID {
		t.Fatal(inv)
	}
	if inv.QuickAccess[0].Label != "Pictures" || inv.QuickAccess[0].Path != "Photos" || inv.QuickAccess[1].Path != "" || inv.QuickAccess[1].LocationID != disk.ID {
		t.Fatal(inv.QuickAccess)
	}
}

func TestOverviewReportsSystemMountsAndPartitionsWithoutGrantingAccess(t *testing.T) {
	f := setup(t)
	total := int64(100_000)
	f.mounts = append(f.mounts,
		cpu.StorageMount{Path: "/", Type: "btrfs", Root: "/@", ID: 17, Source: "/dev/sdd2"},
		cpu.StorageMount{Path: "/home", Type: "btrfs", Root: "/@home", ID: 18, Source: "/dev/sdd2"},
		cpu.StorageMount{Path: "/var/lib/nexora-data", Type: "btrfs", Root: "/@data", ID: 19, Source: "/dev/sdd2"},
	)
	f.devices = append(f.devices, cpu.StorageDevice{Name: "sdd", System: true, Partitions: []string{"sdd1", "sdd2"},
		Filesystems: []cpu.StorageFilesystem{{TotalBytes: &total, MountIDs: map[string]uint64{"/": 17, "/home": 18}}}})
	inv := f.locations(t)
	if len(inv.Locations) != 1 || inv.Locations[0].MountPath != testMount {
		t.Fatalf("unexpected browsable locations: %+v", inv.Locations)
	}
	if o := inv.Overview.Mounts; len(o) != 2 || o[0].Path != "/" || o[0].TotalBytes == nil || *o[0].TotalBytes != total || o[1].Path != "/home" {
		t.Fatalf("unexpected system mounts: %+v", o)
	}
	parts := inv.Overview.Drives[0].Partitions
	if len(parts) != 2 || parts[0].Name != "sdd1" || len(parts[0].Mounts) != 0 || !slices.Equal(parts[1].Mounts, []string{"/", "/home"}) {
		t.Fatalf("unexpected partitions: %+v", parts)
	}
	if _, err := New([]RootConfig{{MountPath: "/"}}, func() []cpu.StorageDevice { return f.devices }); err == nil {
		t.Fatal("raw root was allowed as a browsable location")
	}
}

func TestMetadataListingHiddenAndSpecialEntries(t *testing.T) {
	f := setup(t)
	f.file(t, "a name", "secret content")
	f.file(t, ".hidden", "x")
	f.file(t, "big", "another longer text")
	if err := unix.Mkfifo(filepath.Join(f.dir, "fifo"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("a name", filepath.Join(f.dir, "link")); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(f.dir, "Z"), 0700); err != nil {
		t.Fatal(err)
	}
	var out listing
	f.call(t, "GET", f.query("list", "")+"&sort=size&descending=true", "", 200, "", &out)
	if !out.Writable || out.Directory.Name != "Pool" || len(out.Entries) != 3 || out.Entries[0].Name != "Z" || out.Entries[1].Name != "big" || out.Next != nil {
		t.Fatal(out)
	}
	e := out.Entries[2]
	if e.Name != "a name" || e.Size != 14 || e.Modified <= 0 || e.Permissions != "600" || e.Type != "file" {
		t.Fatal(e)
	}
	var info map[string]entry
	f.call(t, "GET", f.query("info", e.Path), "", 200, "", &info)
	if info["entry"] != e {
		t.Fatal(info)
	}
	f.call(t, "GET", f.query("list", "")+"&hidden=true&sort=modified", "", 200, "", &out)
	if len(out.Entries) != 4 {
		t.Fatal(out)
	}
	for _, p := range []string{"link", "fifo", "absent"} {
		f.call(t, "GET", f.query("info", p), "", 404, "not_found", nil)
	}
}

func TestPaginationStableOrderAndChanges(t *testing.T) {
	f := setup(t)
	for i := 0; i < pageSize+33; i++ {
		f.file(t, fmt.Sprintf("%03d", i), "")
	}
	var first, last listing
	f.call(t, "GET", f.query("list", ""), "", 200, "", &first)
	if len(first.Entries) != pageSize || first.Next == nil || first.Entries[0].Name != "000" {
		t.Fatal(first)
	}
	next := f.query("list", "") + "&cursor=" + *first.Next
	f.call(t, "GET", next, "", 200, "", &last)
	if len(last.Entries) != 33 || last.Next != nil || last.Entries[0].Name != "100" {
		t.Fatal(last)
	}
	f.call(t, "GET", next+"&descending=true", "", 409, "directory_changed", nil)
	f.file(t, "001", "changed size")
	f.call(t, "GET", next, "", 409, "directory_changed", nil)
}

func TestCreateRenameAndConflicts(t *testing.T) {
	f := setup(t)
	e := f.post(t, "mkdir", "", "Photos", 200, "")
	if e.Type != "directory" || e.Path != "Photos" || e.Permissions != "700" {
		t.Fatal(e)
	}
	f.post(t, "mkdir", "", "Photos", 409, "already_exists")
	f.file(t, "Photos/before", "text")
	f.file(t, "Photos/existing", "existing")
	f.post(t, "rename", "Photos/before", "existing", 409, "already_exists")
	if e = f.post(t, "rename", "Photos/before", "after", 200, ""); e.Path != "Photos/after" || e.Size != 4 {
		t.Fatal(e)
	}
	f.call(t, "GET", f.query("info", "Photos/before"), "", 404, "not_found", nil)
	f.post(t, "rename", "Photos", "Album", 200, "")
	f.post(t, "rename", "", "new-root", 400, "invalid_path")
	f.post(t, "mkdir", "Album", "nested", 200, "")
	f.call(t, "GET", f.query("info", "Album/existing"), "", 200, "", nil)
}

func TestScopedPathsNoLinksAndNoFallback(t *testing.T) {
	f := setup(t)
	if err := os.Mkdir(filepath.Join(f.dir, "scope"), 0700); err != nil {
		t.Fatal(err)
	}
	f.file(t, "outside", "private")
	if err := os.Symlink("..", filepath.Join(f.dir, "scope", "link")); err != nil {
		t.Fatal(err)
	}
	f.post(t, "mkdir", "scope/link", "new", 404, "not_found")
	f.post(t, "rename", "scope/link", "new", 404, "not_found")
	f.s.roots[0].Writable = false
	f.s.roots[0].Path = "scope"
	oldID := f.id
	f.id = f.locations(t).Locations[0].ID
	if f.id == oldID {
		t.Fatal("subtree must affect location identity")
	}
	f.call(t, "GET", f.query("info", "link/outside"), "", 404, "not_found", nil)
	f.post(t, "mkdir", "link", "new", 403, "read_only")
	f.post(t, "rename", "link", "new", 403, "read_only")
	for _, p := range []string{"/outside", "../outside", "a/../b", "a//b", "./a", "a/", "a\\b", "a\x00b", ".ssh", "nexora-data"} {
		f.call(t, "GET", f.query("list", p), "", 400, "invalid_path", nil)
	}
	for _, n := range []string{"", ".", "..", "a/b", "a\\b", "x\n", " space", strings.Repeat("é", 128)} {
		f.post(t, "mkdir", "", n, 400, "invalid_name")
	}
	f.s.roots[0].Path = "scope/link"
	if len(f.locations(t).Locations) != 0 {
		t.Fatal("symlink root exposed")
	}
}

func TestStaleMountReadOnlyAndMissingUUID(t *testing.T) {
	f := setup(t)
	f.mounts[0].ReadOnly = true
	f.post(t, "mkdir", "", "should-fail", 403, "read_only")
	f.mounts[0].ReadOnly = false
	f.devices[0].System = true
	f.post(t, "mkdir", "", "should-fail", 403, "read_only")
	f.devices[0].System = false
	f.s.uuid = func(int, string, bool) string { return "" }
	f.post(t, "mkdir", "", "should-fail", 503, "location_unavailable")
	f.s.uuid = func(int, string, bool) string { return testUUID }
	f.mounts[0].Root = "/other"
	f.post(t, "mkdir", "", "should-fail", 503, "location_unavailable")
	f.mounts[0].Root = "/main_pool"
	f.mounts[0].ID++
	f.post(t, "mkdir", "", "should-fail", 503, "location_unavailable")
	f.devices[0].Filesystems[0].MountIDs[testMount]++
	f.post(t, "mkdir", "", "should-fail", 503, "location_unavailable")
	f.mounts[0].ID--
	f.devices[0].Filesystems[0].MountIDs[testMount]--
	reads := 0
	f.s.mounts = func() ([]cpu.StorageMount, error) {
		reads++
		if reads == 1 {
			return f.mounts, nil
		}
		return nil, nil
	}
	f.post(t, "mkdir", "", "should-fail", 503, "location_unavailable")
	if _, err := os.Stat(filepath.Join(f.dir, "should-fail")); !os.IsNotExist(err) {
		t.Fatal("disconnected location was written")
	}
}

func TestConfigurationAndMalformedRequests(t *testing.T) {
	f := setup(t)
	for _, cfg := range []RootConfig{{MountPath: "/"}, {MountPath: "/proc"}, {MountPath: "/", Path: "etc/nexora"}, {MountPath: "/Storage/../etc"}, {MountPath: "/", Path: "var/log", Writable: true, UUID: testUUID}, {MountPath: testMount, Writable: true}, {MountPath: testMount, UUID: "not a UUID"}} {
		if _, err := New([]RootConfig{cfg}, f.s.storage); err == nil {
			t.Fatal(cfg)
		}
	}
	if _, err := New([]RootConfig{{MountPath: "/", Path: "etc/nginx", Name: "Config"}, {MountPath: "/home", Path: "user", Name: "Home"}}, f.s.storage); err != nil {
		t.Fatal(err)
	}
	for _, query := range []string{"&sort=bad", "&path=again", "&unknown=1", "&hidden=yes", "&cursor=?", "&descending=false&descending=true"} {
		f.call(t, "GET", f.query("list", "")+query, "", 400, "invalid_query", nil)
	}
	body := fmt.Sprintf(`{"location_id":"%s","path":"","name":"x"`, f.id)
	for _, b := range []string{body + `,"extra":"bad"}`, body + `,"name":"y"}`, body + `}{}`, body + strings.Repeat(" ", 17000) + "}", `{"name":"x","path":null}`} {
		f.call(t, "POST", "mkdir", b, 400, "invalid_query", nil)
	}
}

func TestProtectedNamesAndWritableScope(t *testing.T) {
	f := setup(t)
	for _, name := range []string{".env", ".ENV.production", "SECRET.txt", "private-key", "local.passwords.json", "app-token.ini", "Nexora", "nETbIRd", "auth.DB", "auth.sqlite3-wal", "id_rsa", "host.PEM", "ca.Crt", "bundle.p12", "server.key", "store.kdbx"} {
		f.file(t, name, "")
		f.call(t, "GET", f.query("info", name), "", 400, "invalid_path", nil)
		f.post(t, "mkdir", "", name, 400, "invalid_name")
	}
	for _, name := range []string{"Vacation Photos", "keyboard.png", "notes.md", "db-design.txt", "secretary.pdf", "environment.json"} {
		f.file(t, name, "")
		f.call(t, "GET", f.query("info", name), "", 200, "", nil)
	}
	var out listing
	f.call(t, "GET", f.query("list", "")+"&hidden=true", "", 200, "", &out)
	if len(out.Entries) != 6 {
		t.Fatal(out.Entries)
	}
	cfg := f.s.roots[0]
	cfg.Path = "Shared"
	if _, err := New([]RootConfig{cfg}, f.s.storage); err == nil {
		t.Fatal("accepted writable subtree")
	}
	f.s.roots[0].Subvolume = ""
	if len(f.locations(t).Locations) != 0 {
		t.Fatal("unverified writable subvolume")
	}
}

func TestPermissionsAndScanLimit(t *testing.T) {
	f := setup(t)
	if err := os.Mkdir(filepath.Join(f.dir, "readable"), 0500); err != nil {
		t.Fatal(err)
	}
	if os.Geteuid() != 0 {
		var out listing
		f.call(t, "GET", f.query("list", "readable"), "", 200, "", &out)
		if out.Writable || out.Entries == nil || len(out.Entries) != 0 {
			t.Fatal(out)
		}
		f.post(t, "mkdir", "readable", "denied", 403, "permission_denied")
		if err := os.Mkdir(filepath.Join(f.dir, "private"), 0000); err != nil {
			t.Fatal(err)
		}
		f.call(t, "GET", f.query("list", "private"), "", 403, "permission_denied", nil)
	}
	for i := 0; i < cap(f.s.scans); i++ {
		f.s.scans <- struct{}{}
	}
	f.call(t, "GET", f.query("list", ""), "", 503, "location_unavailable", nil)
	f.call(t, "GET", f.query("info", ""), "", 200, "", nil)
}

func TestDefaultsAndDisabledPolicy(t *testing.T) {
	f := setup(t)
	for _, test := range []struct {
		roots []RootConfig
		want  int
	}{{nil, 1}, {[]RootConfig{}, 0}} {
		s, err := New(test.roots, f.s.storage)
		if err != nil {
			t.Fatal(err)
		}
		s.openMount, s.mounts, s.uuid = f.s.openMount, f.s.mounts, f.s.uuid
		f.s = s
		inv := f.locations(t)
		if len(inv.Locations) != test.want || test.want == 1 && !inv.Locations[0].ReadOnly {
			t.Fatal(inv)
		}
	}
}

func TestKernelRejectsCrossingMount(t *testing.T) {
	// Observe mount IDs only. No enumeration, content access or mount changes.
	var top, child unix.Statx_t
	if unix.Statx(unix.AT_FDCWD, "/", 0, unix.STATX_MNT_ID, &top) != nil ||
		unix.Statx(unix.AT_FDCWD, "/proc", 0, unix.STATX_MNT_ID, &child) != nil ||
		child.Mnt_id == top.Mnt_id {
		t.Skip("no separate procfs mount available")
	}
	fd, err := openMount("/")
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(fd)
	other, err := openScoped(fd, "proc", unix.O_PATH)
	if other >= 0 {
		unix.Close(other)
	}
	if err != unix.EXDEV {
		t.Fatalf("cross-mount lookup returned %v", err)
	}
}

func TestExplicitSystemScopeIsReadOnly(t *testing.T) {
	f := setup(t)
	if err := os.MkdirAll(filepath.Join(f.dir, "var/log"), 0700); err != nil {
		t.Fatal(err)
	}
	f.s.roots = []RootConfig{{MountPath: "/", Path: "var/log", Name: "Logs"}}
	f.mounts[0].Path = "/"
	fs := &f.devices[0].Filesystems[0]
	fs.Mounts = []string{"/"}
	fs.MountIDs = map[string]uint64{"/": f.mounts[0].ID}
	inv := f.locations(t)
	if len(inv.Locations) != 1 || !inv.Locations[0].ReadOnly || !inv.Locations[0].System || inv.Locations[0].MountPath != "/var/log" || len(inv.QuickAccess) != 1 {
		t.Fatal(inv)
	}
	f.id = inv.Locations[0].ID
	f.post(t, "mkdir", "", "never", 403, "read_only")
}
