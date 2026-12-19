package files

import (
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"regexp"
	"strings"

	"golang.org/x/sys/unix"
)

type request struct {
	LocationID, Path, Name, Sort, Cursor string
	Descending, Hidden                   bool
}

type failure struct {
	status int
	code   string
}

func (f failure) Error() string { return f.code }

var (
	invalidQuery = failure{400, "invalid_query"}
	invalidPath  = failure{400, "invalid_path"}
	invalidName  = failure{400, "invalid_name"}
	readOnly     = failure{403, "read_only"}
	changed      = failure{409, "directory_changed"}
	tooLarge     = failure{413, "directory_too_large"}
	unavailable  = failure{503, "location_unavailable"}
	idPattern    = regexp.MustCompile(`^[0-9a-f]{32}$`)
)

func explain(err error) failure {
	var f failure
	if errors.As(err, &f) {
		return f
	}
	switch err {
	case unix.ENOENT, unix.ENOTDIR, unix.ELOOP, unix.EXDEV:
		return failure{404, "not_found"}
	case unix.EACCES, unix.EPERM:
		return failure{403, "permission_denied"}
	case unix.EROFS:
		return readOnly
	case unix.EEXIST, unix.ENOTEMPTY:
		return failure{409, "already_exists"}
	case unix.ENODEV, unix.ESTALE, unix.EIO, unix.ENOSYS:
		return unavailable
	case unix.ENAMETOOLONG:
		return invalidPath
	}
	return failure{500, "server_error"}
}

func (s *Service) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	result, err := s.handle(w, r)
	if err != nil {
		f := explain(err)
		w.WriteHeader(f.status)
		result = map[string]string{"error": f.code}
	}
	_ = json.NewEncoder(w).Encode(result)
}

func (s *Service) handle(w http.ResponseWriter, r *http.Request) (any, error) {
	route := strings.TrimPrefix(r.URL.Path, "/api/v1/files/")
	switch route {
	case "locations", "info", "list":
		if r.Method != http.MethodGet {
			return nil, failure{405, "method_not_allowed"}
		}
	case "mkdir", "rename":
		if r.Method != http.MethodPost {
			return nil, failure{405, "method_not_allowed"}
		}
	default:
		return nil, failure{404, "not_found"}
	}
	if route == "locations" {
		if r.URL.RawQuery != "" {
			return nil, invalidQuery
		}
		inv, _, err := s.discover("")
		return inv, err
	}
	var q request
	var err error
	if r.Method == http.MethodPost {
		q, err = readMutation(w, r)
	} else {
		q, err = readQuery(r.URL.RawQuery, route == "list")
	}
	if err != nil {
		return nil, err
	}
	if !idPattern.MatchString(q.LocationID) {
		return nil, invalidQuery
	}
	if !validPath(q.Path) {
		return nil, invalidPath
	}
	_, root, err := s.discover(q.LocationID)
	if err != nil {
		return nil, err
	}
	defer unix.Close(root.fd)
	if route == "list" {
		select {
		case s.scans <- struct{}{}:
			defer func() { <-s.scans }()
		default:
			return nil, unavailable
		}
		return root.list(r.Context(), q)
	}
	var e entry
	if route == "info" {
		e, err = metadata(root.fd, q.Path, root.Name)
	} else {
		e, err = s.mutate(root, q, route == "rename")
	}
	return map[string]entry{"entry": e}, err
}

func readQuery(raw string, list bool) (request, error) {
	if len(raw) > 8192 {
		return request{}, invalidQuery
	}
	v, err := url.ParseQuery(raw)
	if err != nil || !v.Has("path") {
		return request{}, invalidQuery
	}
	for key, values := range v {
		if len(values) != 1 {
			return request{}, invalidQuery
		}
		switch key {
		case "location_id", "path":
		case "sort", "descending", "hidden", "cursor":
			if !list {
				return request{}, invalidQuery
			}
		default:
			return request{}, invalidQuery
		}
	}
	q := request{LocationID: v.Get("location_id"), Path: v.Get("path"), Sort: v.Get("sort"), Cursor: v.Get("cursor")}
	if !v.Has("sort") {
		q.Sort = "name"
	}
	if q.Sort != "name" && q.Sort != "size" && q.Sort != "modified" || len(q.Cursor) > 64 || v.Has("cursor") && q.Cursor == "" {
		return request{}, invalidQuery
	}
	for _, key := range []string{"hidden", "descending"} {
		if v.Has(key) && v.Get(key) != "true" && v.Get(key) != "false" {
			return request{}, invalidQuery
		}
	}
	q.Hidden, q.Descending = v.Get("hidden") == "true", v.Get("descending") == "true"
	return q, nil
}

func readMutation(w http.ResponseWriter, r *http.Request) (request, error) {
	if r.URL.RawQuery != "" {
		return request{}, invalidQuery
	}
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || media != "application/json" {
		return request{}, failure{415, "expected_json"}
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16*1024))
	// Require each exact field once, including an explicit empty root path.
	start, err := dec.Token()
	if err != nil || start != json.Delim('{') {
		return request{}, invalidQuery
	}
	values := map[string]string{}
	for dec.More() {
		key, err := dec.Token()
		if err != nil || key != "location_id" && key != "path" && key != "name" {
			return request{}, invalidQuery
		}
		k := key.(string)
		if _, seen := values[k]; seen {
			return request{}, invalidQuery
		}
		tok, err := dec.Token()
		value, ok := tok.(string)
		if err != nil || !ok {
			return request{}, invalidQuery
		}
		values[k] = value
	}
	if end, err := dec.Token(); err != nil || end != json.Delim('}') || len(values) != 3 {
		return request{}, invalidQuery
	}
	if _, err := dec.Token(); err != io.EOF {
		return request{}, invalidQuery
	}
	if !validName(values["name"]) {
		return request{}, invalidName
	}
	return request{LocationID: values["location_id"], Path: values["path"], Name: values["name"]}, nil
}
