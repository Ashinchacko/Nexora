//go:build !linux

package storage

import (
	"context"
	"errors"
)

func ReadLinux(context.Context, bool) (Inventory, error) {
	return Inventory{}, errors.New("storage inventory requires Linux")
}

func WriteHealthCache(context.Context, string) error {
	return errors.New("storage health requires Linux")
}
