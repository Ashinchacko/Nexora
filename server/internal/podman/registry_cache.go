package podman

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"sync"
)

// RegistryCache lets the local systemd timer and the HTTPS client share a scan.
// Only the broker writes its root-owned cache, and only sanitized results are stored.
type RegistryCache struct {
	dir     string
	mu      sync.Mutex
	running map[string]*registryRun
}

type registryRun struct {
	done   chan struct{}
	result RegistryScan
	err    error
}

func NewRegistryCache(dir string) *RegistryCache {
	return &RegistryCache{dir: dir, running: make(map[string]*registryRun)}
}

func (cache *RegistryCache) path(owner Context) (string, error) {
	info, err := os.Lstat(cache.dir)
	if err != nil || !info.IsDir() || info.Mode().Perm() != 0700 || !rootOwned(info) {
		return "", unavailable()
	}
	return filepath.Join(cache.dir, "registry-"+owner.ID+"-"+strconv.Itoa(owner.UID)+".json"), nil
}

func (cache *RegistryCache) cached(owner Context) (RegistryScan, error) {
	var scan RegistryScan
	path, err := cache.path(owner)
	if err != nil {
		return scan, err
	}
	input, err := os.Open(path)
	if err != nil {
		if os.IsNotExist(err) {
			return scan, absent()
		}
		return scan, unavailable()
	}
	defer input.Close()
	data, err := io.ReadAll(io.LimitReader(input, MaxResponse+1))
	if err != nil || len(data) > MaxResponse || json.Unmarshal(data, &scan) != nil || scan.CheckedAt.IsZero() {
		return RegistryScan{}, unavailable()
	}
	return scan, nil
}

func (cache *RegistryCache) check(ctx context.Context, owner Context, scan func() (RegistryScan, error)) (RegistryScan, error) {
	cache.mu.Lock()
	key := owner.ID + ":" + strconv.Itoa(owner.UID)
	if active := cache.running[key]; active != nil {
		cache.mu.Unlock()
		select {
		case <-active.done:
			return active.result, active.err
		case <-ctx.Done():
			return RegistryScan{}, unavailable()
		}
	}
	active := &registryRun{done: make(chan struct{})}
	cache.running[key] = active
	cache.mu.Unlock()
	active.result, active.err = scan()
	if active.err == nil {
		if err := cache.save(owner, active.result); err != nil {
			active.err = unavailable()
		}
	}
	cache.mu.Lock()
	delete(cache.running, key)
	close(active.done)
	cache.mu.Unlock()
	return active.result, active.err
}

func (cache *RegistryCache) save(owner Context, scan RegistryScan) error {
	path, err := cache.path(owner)
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(cache.dir, ".registry-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	err = json.NewEncoder(file).Encode(scan)
	closeErr := file.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(file.Name(), path)
}
