package nexora

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"unicode"

	"golang.org/x/sys/unix"
)

// A host operator publishes only explicitly approved units into this directory.
// The web process has no access to the system journal and cannot write exports.
const serviceLogDirectory = "/var/log/nexora-services"

const maxServiceLog = 24 * 1024

func openServiceLog(directory, id string) (*os.File, error) {
	if !validConcrete(id) || criticalUnit(id) {
		return nil, os.ErrPermission
	}
	dirFD, err := unix.Open(directory, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	defer unix.Close(dirFD)
	var directoryStat unix.Stat_t
	if err = unix.Fstat(dirFD, &directoryStat); err != nil || directoryStat.Uid != 0 || directoryStat.Mode&0022 != 0 {
		return nil, os.ErrPermission
	}
	name := id + ".log"
	fd, err := unix.Openat(dirFD, name, unix.O_RDONLY|unix.O_NONBLOCK|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(fd), filepath.Join(directory, name))
	stat, err := file.Stat()
	if err != nil || !stat.Mode().IsRegular() || stat.Mode().Perm()&0037 != 0 ||
		stat.Sys().(*syscall.Stat_t).Uid != 0 || stat.Sys().(*syscall.Stat_t).Nlink != 1 {
		file.Close()
		return nil, os.ErrPermission
	}
	return file, nil
}

func serviceLogAvailable(id string) bool {
	file, err := openServiceLog(serviceLogDirectory, id)
	if err != nil {
		return false
	}
	file.Close()
	return true
}

func readServiceLog(file *os.File) (string, bool, error) {
	stat, err := file.Stat()
	if err != nil {
		return "", false, err
	}
	offset := max(int64(0), stat.Size()-maxServiceLog)
	data, err := io.ReadAll(io.NewSectionReader(file, offset, maxServiceLog))
	if err != nil {
		return "", false, err
	}
	log := strings.ToValidUTF8(string(data), "")
	if offset > 0 {
		if _, complete, ok := strings.Cut(log, "\n"); ok {
			log = complete
		}
	}
	return strings.Map(func(r rune) rune {
		if r == '\n' || r == '\t' || !unicode.IsControl(r) {
			return r
		}
		return -1
	}, log), offset > 0, nil
}

func serviceLogMissing(err error) bool {
	return errors.Is(err, os.ErrNotExist) || errors.Is(err, os.ErrPermission) || errors.Is(err, unix.ELOOP) ||
		errors.Is(err, unix.ENOTDIR)
}
