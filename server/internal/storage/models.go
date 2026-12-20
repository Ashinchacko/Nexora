package storage

type Inventory struct {
	TimestampMS int64    `json:"timestamp_ms"`
	Devices     []Device `json:"devices"`
	Arrays      []Device `json:"arrays"`
}

type Device struct {
	ID           string   `json:"id"`
	Device       string   `json:"device"`
	Name         string   `json:"name"`
	Path         string   `json:"path"`
	Kind         string   `json:"kind"`
	Model        string   `json:"model"`
	Vendor       string   `json:"vendor"`
	Identifier   string   `json:"identifier"`
	Transport    string   `json:"transport"`
	Removable    bool     `json:"removable"`
	System       bool     `json:"system"`
	RAIDIDs      []string `json:"raid_ids"`
	Generation   string   `json:"-"`
	DiskSequence uint64   `json:"-"`

	Health            string   `json:"health"`
	TemperatureC      *float64 `json:"temperature_c"`
	PowerOnHours      *uint64  `json:"power_on_hours"`
	WearPercent       *uint64  `json:"wear_percent"`
	CriticalWarning   *uint64  `json:"critical_warning"`
	SMARTObservedAtMS int64    `json:"smart_observed_at_ms,omitempty"`

	CapacityBytes        *uint64      `json:"capacity_bytes"`
	FilesystemTotalBytes *uint64      `json:"filesystem_total_bytes"`
	UsedBytes            *uint64      `json:"used_bytes"`
	AvailableBytes       *uint64      `json:"available_bytes"`
	UnallocatedBytes     *uint64      `json:"unallocated_bytes"`
	Filesystems          []Filesystem `json:"filesystems"`
	ReadBytesPerSecond   *float64     `json:"read_bytes_per_second"`
	WriteBytesPerSecond  *float64     `json:"write_bytes_per_second"`

	Level               string   `json:"level,omitempty"`
	State               string   `json:"state,omitempty"`
	ConfiguredMembers   *int     `json:"configured_members"`
	ActiveMembers       *int     `json:"active_members"`
	FailedMembers       *int     `json:"failed_members"`
	SpareMembers        *int     `json:"spare_members"`
	SyncAction          string   `json:"sync_action,omitempty"`
	SyncProgressPercent *float64 `json:"sync_progress_percent"`
	Members             []Member `json:"members"`
}

type Filesystem struct {
	ID             string   `json:"id"`
	Type           string   `json:"type"`
	MountPoints    []string `json:"mount_points"`
	TotalBytes     *uint64  `json:"total_bytes"`
	UsedBytes      *uint64  `json:"used_bytes"`
	AvailableBytes *uint64  `json:"available_bytes"`
	Profiles       []string `json:"profiles"`
}

type Member struct {
	Slot          *int    `json:"slot"`
	DeviceID      string  `json:"device_id,omitempty"`
	Device        string  `json:"device"`
	Path          string  `json:"path"`
	Model         string  `json:"model"`
	CapacityBytes *uint64 `json:"capacity_bytes"`
	State         string  `json:"state"`
}
