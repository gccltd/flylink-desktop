package grant

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
)

// FileEpochStore persists revocation-epoch floors in one JSON file
// (atomic temp+rename, 0600). It stores no grant, config or credential
// material — only epoch numbers per subject/device scope.
type FileEpochStore struct{ Path string }

func (s FileEpochStore) Load() (Epochs, error) {
	data, err := os.ReadFile(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return Epochs{}, nil
	}
	if err != nil {
		return Epochs{}, err
	}
	var e Epochs
	if err := json.Unmarshal(data, &e); err != nil {
		return Epochs{}, err
	}
	return e, nil
}

func (s FileEpochStore) Save(e Epochs) error {
	data, err := json.Marshal(e)
	if err != nil {
		return err
	}
	dir := filepath.Dir(s.Path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".grant-epochs-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	defer os.Remove(name)
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(name, s.Path)
}
