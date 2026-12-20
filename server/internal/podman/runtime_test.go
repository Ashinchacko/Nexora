package podman

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
)

func requireRuntimeCode(t *testing.T, err error, expected string) {
	t.Helper()
	var problem *Error
	if !errors.As(err, &problem) || problem.Code != expected {
		t.Fatalf("runtime error = %#v, want %q", err, expected)
	}
}

func TestMissingPodmanAndInvalidRequestsNeverDispatch(t *testing.T) {
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}},
		Installed: func() bool { return false },
		Run: func(context.Context, Context, string, ...string) ([]byte, error) {
			t.Fatal("unsupported request invoked a host command")
			return nil, nil
		},
	}
	result, err := runtime.Handle(context.Background(), Request{Operation: "status"})
	if err != nil || result.(Status).Installed {
		t.Fatalf("missing Podman status = %#v, %v", result, err)
	}
	_, err = runtime.Handle(context.Background(), Request{Operation: "inventory", Context: "photos", Kind: "containers"})
	requireRuntimeCode(t, err, "podman_not_installed")

	runtime.Installed = func() bool { return true }
	for name, fixture := range map[string]struct {
		request Request
		code    string
	}{
		"unknown owner":    {Request{Operation: "inventory", Context: "other", Kind: "containers"}, "context_unavailable"},
		"extra argument":   {Request{Operation: "inventory", Context: "photos", Kind: "containers", Action: "exec"}, "invalid_request"},
		"unsupported verb": {Request{Operation: "action", Context: "photos", Kind: "containers", ID: strings.Repeat("a", 64), Action: "delete"}, "invalid_request"},
		"argument as ID":   {Request{Operation: "detail", Context: "photos", Kind: "containers", ID: "--all"}, "invalid_request"},
		"short ID":         {Request{Operation: "update_apply", Context: "photos", Kind: "containers", ID: "deadbeef"}, "invalid_request"},
		"unit path":        {Request{Operation: "logs", Context: "photos", Kind: "services", ID: "/tmp/photos.service"}, "invalid_request"},
		"unit template":    {Request{Operation: "action", Context: "photos", Kind: "services", ID: "photos@.service", Action: "restart"}, "invalid_request"},
	} {
		t.Run(name, func(t *testing.T) {
			_, err := runtime.Handle(context.Background(), fixture.request)
			requireRuntimeCode(t, err, fixture.code)
		})
	}
}

func TestInventoryDoesNotMergePodmanOwnerContexts(t *testing.T) {
	id := strings.Repeat("a", 64)
	ctx := context.Background()
	owners := []Context{{ID: "photos", Owner: "alice", UID: 1001}, {ID: "system", Owner: "root", UID: 0}}
	runtime := &Runtime{
		Contexts:  owners,
		Installed: func() bool { return true },
		Run: func(_ context.Context, owner Context, program string, args ...string) ([]byte, error) {
			if program == "podman" && slices.Equal(args, []string{"ps", "--all", "--no-trunc", "--pod", "--format", "json"}) {
				return []byte(fmt.Sprintf(`[{"Id":%q,"Names":[%q],"State":"running","Status":"Up (unhealthy)",
					"Image":"registry.example.test/photos:stable","Labels":{"private":"sensitive-label"}}]`, id, owner.ID+"-photos")), nil
			}
			if program == "systemctl" {
				return nil, errors.New("systemd fixture is unavailable")
			}
			t.Fatalf("unexpected command: %s %q", program, args)
			return nil, nil
		},
	}
	for _, owner := range owners {
		result, err := runtime.Handle(ctx, Request{Operation: "inventory", Context: owner.ID, Kind: "containers"})
		if err != nil {
			t.Fatal(err)
		}
		rows := result.([]Resource)
		if len(rows) != 1 || rows[0].ID != id || rows[0].Context != owner.ID || rows[0].Owner != owner.Owner ||
			rows[0].Rootless != (owner.UID != 0) || rows[0].Name != owner.ID+"-photos" || rows[0].Health != "unhealthy" {
			t.Fatalf("%s returned wrong inventory: %+v", owner.ID, rows)
		}
		response, err := json.Marshal(rows)
		if err != nil || strings.Contains(string(response), "sensitive-label") {
			t.Fatalf("inventory exposed a raw label: %s, %v", response, err)
		}
	}
}

func TestContainerDetailsProjectFieldsAndOmitRuntimeSecrets(t *testing.T) {
	id := strings.Repeat("b", 64)
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
			if program == "systemctl" {
				return nil, errors.New("systemd fixture is unavailable")
			}
			if program != "podman" || !slices.Equal(args, []string{"container", "inspect", "--", id}) {
				t.Fatalf("unexpected detail command: %s %q", program, args)
			}
			return []byte(fmt.Sprintf(`[{"Id":%q, "Name":"photos", "ImageName":"registry.example.test/photos:stable",
				"State":{"Running":true,"Status":"running","StartedAt":"2026-12-12T00:00:00Z",
					"Health":{"Status":"healthy","Log":[{"Output":"health-secret-marker"}]}},
				"RestartCount":0,"HostConfig":{"Memory":1048576},"Config":{"Env":["PASSWORD=secret-env-marker"],
					"Labels":{"registry-auth":"secret-label-marker"}},
				"Mounts":[{"Type":"bind","Source":"/home/alice/secret-source-marker","Destination":"/data","RW":false}],
				"NetworkSettings":{"Ports":{"443/tcp":[{"HostIp":"127.0.0.1","HostPort":"9443"}]},
					"Networks":{"photos-net":{"MacAddress":"mac-not-exported-marker"}}}}]`, id)), nil
		},
	}
	result, err := runtime.Handle(context.Background(), Request{
		Operation: "detail", Context: "photos", Kind: "containers", ID: id,
	})
	if err != nil {
		t.Fatal(err)
	}
	detail := result.(Resource)
	if detail.Name != "photos" || detail.Health != "healthy" || detail.MemoryLimitBytes == nil ||
		*detail.MemoryLimitBytes != 1048576 || detail.RestartCount == nil || *detail.RestartCount != 0 {
		t.Fatalf("unexpected detail: %+v", detail)
	}
	if len(detail.Mounts) != 1 || !detail.Mounts[0].ReadOnly || detail.Mounts[0].Destination != "/data" ||
		len(detail.Ports) != 1 || detail.Ports[0].HostPort != 9443 || !slices.Equal(detail.Networks, []string{"photos-net"}) {
		t.Fatalf("unexpected storage and network details: %+v", detail)
	}
	response, err := json.Marshal(detail)
	if err != nil {
		t.Fatal(err)
	}
	for _, marker := range []string{"secret-env-marker", "health-secret-marker", "secret-label-marker", "secret-source-marker", "mac-not-exported-marker"} {
		if strings.Contains(string(response), marker) {
			t.Errorf("container response exposed %s: %s", marker, response)
		}
	}
}

func TestInventoryCapsUntrustedCLIResponses(t *testing.T) {
	for name, output := range map[string][]byte{
		"bytes": make([]byte, maxCLIBytes+1),
		"rows":  []byte("[" + strings.Repeat("{},", maxInventory) + "{}]"),
	} {
		t.Run(name, func(t *testing.T) {
			runtime := &Runtime{
				Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}},
				Installed: func() bool { return true },
				Run: func(context.Context, Context, string, ...string) ([]byte, error) {
					return output, nil
				},
			}
			_, err := runtime.Handle(context.Background(), Request{
				Operation: "inventory", Context: "photos", Kind: "containers",
			})
			requireRuntimeCode(t, err, "unavailable")
		})
	}
}

func TestStandaloneLifecycleUsesExactIDAndVerifiesResult(t *testing.T) {
	id := strings.Repeat("4", 64)
	for name, fixture := range map[string]struct {
		verb, before, after string
		allowed, restarts   bool
		failWith            string
	}{
		"start":                {verb: "start", before: "exited", after: "running", allowed: true},
		"stop":                 {verb: "stop", before: "running", after: "stopped", allowed: true},
		"restart":              {verb: "restart", before: "running", after: "running", allowed: true, restarts: true},
		"restart unverified":   {verb: "restart", before: "running", after: "running", allowed: true, failWith: "conflict"},
		"start unverified":     {verb: "start", before: "exited", after: "exited", allowed: true, failWith: "conflict"},
		"missing local policy": {verb: "start", before: "exited", failWith: "forbidden"},
	} {
		t.Run(name, func(t *testing.T) {
			owner := Context{ID: "photos", Owner: "alice", UID: 1001}
			if fixture.allowed {
				owner.ContainerActions = []string{id}
			}
			mutationCalls := 0
			runtime := &Runtime{
				Contexts:  []Context{owner},
				Installed: func() bool { return true },
				Run: func(_ context.Context, actual Context, program string, args ...string) ([]byte, error) {
					if actual.ID != owner.ID || actual.UID != owner.UID {
						t.Fatalf("selected wrong owner: %+v", actual)
					}
					switch {
					case program == "systemctl" && slices.Contains(args, "--user") &&
						(slices.Contains(args, "list-units") || slices.Contains(args, "list-unit-files")):
						return []byte("[]"), nil
					case program == "podman" && slices.Equal(args, []string{"container", "inspect", "--", id}):
						state := fixture.before
						startedAt := "2026-12-12T00:00:00Z"
						if mutationCalls > 0 {
							state = fixture.after
							if fixture.restarts {
								startedAt = "2026-12-12T00:00:01Z"
							}
						}
						return []byte(fmt.Sprintf(
							`[{"Id":%q,"Name":"photos","State":{"Status":%q,"Running":%t,"StartedAt":%q}}]`,
							id, state, state == "running", startedAt,
						)), nil
					case program == "podman" && slices.Equal(args, []string{"container", fixture.verb, "--", id}):
						mutationCalls++
						return []byte(id), nil
					default:
						t.Fatalf("unexpected lifecycle command: %s %q", program, args)
						return nil, nil
					}
				},
			}
			result, err := runtime.Handle(context.Background(), Request{
				Operation: "action", Context: owner.ID, Kind: "containers", ID: id, Action: fixture.verb,
			})
			if fixture.failWith != "" {
				requireRuntimeCode(t, err, fixture.failWith)
			} else if err != nil || result.(Resource).State != fixture.after {
				t.Fatalf("unexpected verified lifecycle response: %+v, %v", result, err)
			}
			if want := fixture.failWith != "forbidden"; mutationCalls > 1 || (mutationCalls == 1) != want {
				t.Fatalf("lifecycle issued %d mutations, expectation of one = %t", mutationCalls, want)
			}
		})
	}
}

func TestLocallyAllowlistedCriticalServiceRemainsProtected(t *testing.T) {
	unit := "netbird.service"
	runtime := &Runtime{
		Contexts:  []Context{{ID: "system", Owner: "root", ServiceActions: []string{unit}}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
			if program == "systemctl" && slices.Contains(args, "--system") && slices.Contains(args, "show") && args[len(args)-1] == unit {
				return []byte(`Id=netbird.service
LoadState=loaded
ActiveState=active
CanStart=yes
CanStop=yes
FragmentPath=/run/systemd/generator/netbird.service
SourcePath=/etc/containers/systemd/netbird.container
`), nil
			}
			t.Fatalf("critical unit permission invoked %s %q", program, args)
			return nil, nil
		},
	}
	_, err := runtime.Handle(context.Background(), Request{
		Operation: "action", Context: "system", Kind: "services", ID: unit, Action: "restart",
	})
	requireRuntimeCode(t, err, "forbidden")
}

func TestReadOnlyResourcesUseActualInventoryRelationships(t *testing.T) {
	containerID := strings.Repeat("c", 64)
	podID := strings.Repeat("d", 64)
	imageID := strings.Repeat("e", 64)
	networkID := strings.Repeat("f", 64)
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
			switch {
			case program == "systemctl" && slices.Contains(args, "--user") &&
				(slices.Contains(args, "list-units") || slices.Contains(args, "list-unit-files")):
				return []byte("[]"), nil
			case program == "podman" && slices.Equal(args, []string{"ps", "--all", "--no-trunc", "--pod", "--format", "json"}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"Names":["photos"],"ImageID":%q,"Pod":%q,
					"State":"running","Mounts":["photos-data","/bind"],"Networks":["photos-bridge"]}]`, containerID, imageID, podID)), nil
			case program == "podman" && slices.Equal(args, []string{"pod", "ps", "--no-trunc", "--format", "json"}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"Name":"gallery","Status":"Running","Containers":[{"Id":%q}]}]`, podID, containerID)), nil
			case program == "podman" && slices.Equal(args, []string{"images", "--no-trunc", "--digests", "--format", "json"}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"RepoTags":["registry.example.test:8443/photos:stable"],
					"Size":12800,"Created":1760000000}]`, "sha256:"+imageID)), nil
			case program == "podman" && slices.Equal(args, []string{"volume", "ls", "--format", "json"}):
				return []byte(`[{"Name":"photos-data","Driver":"local","Mountpoint":"/var/lib/containers/storage/volumes/photos-data/_data"}]`), nil
			case program == "podman" && slices.Equal(args, []string{"network", "ls", "--format", "json"}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"Name":"photos-bridge","Driver":"bridge","Subnets":[
					{"Subnet":"10.88.0.0/16","Gateway":"10.88.0.1"},{"Subnet":"malformed","Gateway":"invalid"}]}]`, networkID)), nil
			default:
				t.Fatalf("unexpected read-only resource command: %s %q", program, args)
				return nil, nil
			}
		},
	}
	for _, kind := range []string{"pods", "images", "volumes", "networks"} {
		t.Run(kind, func(t *testing.T) {
			result, err := runtime.Handle(context.Background(), Request{
				Operation: "inventory", Context: "photos", Kind: kind,
			})
			if err != nil {
				t.Fatal(err)
			}
			rows := result.([]Resource)
			if len(rows) != 1 || rows[0].Context != "photos" || !slices.Equal(rows[0].ContainerIDs, []string{containerID}) {
				t.Fatalf("bad linked resource %s: %+v", kind, rows)
			}
			row := rows[0]
			switch kind {
			case "pods":
				if row.ID != podID || row.State != "running" || row.MemberCount == nil || *row.MemberCount != 1 {
					t.Errorf("bad pod: %+v", row)
				}
			case "images":
				if row.Repository != "registry.example.test:8443/photos" || row.Tag != "stable" ||
					row.ImageID != "sha256:"+imageID || row.SizeBytes == nil || *row.SizeBytes != 12800 || row.CreatedAt == "" {
					t.Errorf("bad image: %+v", row)
				}
			case "volumes":
				if row.Name != "photos-data" || row.Driver != "local" || row.Mountpoint == "" || row.SizeBytes != nil {
					t.Errorf("bad volume: %+v", row)
				}
			case "networks":
				if row.Driver != "bridge" || !slices.Equal(row.Subnets, []Subnet{{"10.88.0.0/16", "10.88.0.1"}}) {
					t.Errorf("bad network: %+v", row)
				}
			}
		})
	}
}

func TestRecentLogsBoundOutputAndRedactCredentialMarkers(t *testing.T) {
	id := strings.Repeat("5", 64)
	const timestamp = "2026-12-20T07:00:00.100Z"
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
			switch {
			case program == "podman" && slices.Equal(args, []string{"container", "inspect", "--", id}):
				return []byte(fmt.Sprintf(`[{"Id":%q}]`, id)), nil
			case program == "podman" && slices.Equal(args, []string{"container", "logs", "--timestamps", "--tail", "200", "--", id}):
				return []byte(strings.Repeat("Older line "+strings.Repeat("x", 700)+"\n", 205) +
					timestamp + " listening on 8080\n" +
					timestamp + " Authorization: Bearer secret-fixture-marker\n"), nil
			default:
				t.Fatalf("unexpected log command: %s %q", program, args)
				return nil, nil
			}
		},
	}
	result, err := runtime.Handle(context.Background(), Request{
		Operation: "logs", Context: "photos", Kind: "containers", ID: id,
	})
	if err != nil {
		t.Fatal(err)
	}
	logs := result.(Logs)
	if !logs.Truncated || len(logs.Lines) < 2 || len(logs.Lines) > logCount {
		t.Fatalf("wrong log bounds: %d records, truncated=%t", len(logs.Lines), logs.Truncated)
	}
	last := logs.Lines[len(logs.Lines)-2:]
	if last[0].Message != "listening on 8080" || last[0].Timestamp == "" || last[1].Message != "[Sensitive log line omitted]" {
		t.Fatalf("bad projected records: %+v", last)
	}
	data, err := json.Marshal(logs)
	if err != nil || strings.Contains(string(data), "secret-fixture-marker") {
		t.Fatalf("log response leaked fixture credential: %v", err)
	}
}

func TestStatsKeepMissingSamplesDistinctFromMeasuredZero(t *testing.T) {
	id := strings.Repeat("6", 64)
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001}, {ID: "system", Owner: "root", UID: 0}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
			switch {
			case program == "podman" && slices.Equal(args, []string{"container", "inspect", "--", id}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"State":{"Running":true},"HostConfig":{"Memory":2097152}}]`, id)), nil
			case program == "podman" && slices.Contains(args, "stats") && slices.Contains(args, "--no-stream") && args[len(args)-1] == id:
				return []byte(fmt.Sprintf(`[{"id":%q,"cpu_percent":"--","mem_usage":"0B / 2MiB",
					"netio":"512B / 0B","blocki":"-- / 0B"}]`, id)), nil
			default:
				t.Fatalf("unexpected stats command: %s %q", program, args)
				return nil, nil
			}
		},
	}
	for _, owner := range []string{"photos", "system"} {
		result, err := runtime.Handle(context.Background(), Request{
			Operation: "stats", Context: owner, Kind: "containers", ID: id,
		})
		if err != nil {
			t.Fatal(err)
		}
		stats := result.(Stats)
		if stats.CPUPercent != nil || stats.MemoryBytes == nil || *stats.MemoryBytes != 0 ||
			stats.MemoryLimitBytes == nil || *stats.MemoryLimitBytes != 2097152 ||
			stats.BlockInputBytes != nil || stats.BlockOutputBytes == nil || *stats.BlockOutputBytes != 0 {
			t.Fatalf("wrong measured-zero/unavailable handling: %+v", stats)
		}
		if owner == "photos" && (stats.NetworkInputBytes != nil || stats.NetworkOutputBytes != nil) {
			t.Fatalf("rootless statistics reported unsupported network counts: %+v", stats)
		}
		if owner == "system" && (stats.NetworkInputBytes == nil || *stats.NetworkInputBytes != 512 ||
			stats.NetworkOutputBytes == nil || *stats.NetworkOutputBytes != 0) {
			t.Fatalf("wrong rootful network statistics: %+v", stats)
		}
	}
}

func TestQuadletContainerStopUsesItsVerifiedUserService(t *testing.T) {
	id := strings.Repeat("9", 64)
	unit := "photos.service"
	stops := 0
	runtime := &Runtime{
		Contexts:  []Context{{ID: "photos", Owner: "alice", UID: 1001, ServiceActions: []string{unit}}},
		Installed: func() bool { return true },
		Run: func(_ context.Context, owner Context, program string, args ...string) ([]byte, error) {
			if owner.UID != 1001 {
				t.Fatalf("Quadlet request lost the configured user context: %+v", owner)
			}
			switch {
			case program == "podman" && slices.Equal(args, []string{"container", "inspect", "--", id}):
				return []byte(fmt.Sprintf(`[{"Id":%q,"Name":"photos","State":{"Status":"running"},
					"Config":{"Labels":{"PODMAN_SYSTEMD_UNIT":%q}}}]`, id, unit)), nil
			case program == "podman" && slices.Equal(args, []string{"ps", "--all", "--no-trunc", "--pod", "--format", "json"}) && stops == 1:
				return []byte("[]"), nil
			case program == "systemctl" && !slices.Contains(args, "--user"):
				t.Fatal("rootless Quadlet accessed the system service manager")
				return nil, nil
			case program == "systemctl" && slices.Contains(args, "list-units"):
				return []byte(`[{"unit":"photos.service","load":"loaded"}]`), nil
			case program == "systemctl" && slices.Contains(args, "list-unit-files"):
				return []byte(`[{"unit_file":"photos.service"}]`), nil
			case program == "systemctl" && slices.Contains(args, "show") && args[len(args)-1] == unit:
				active := "active"
				if stops == 1 {
					active = "inactive"
				}
				return []byte(fmt.Sprintf(`Id=photos.service
LoadState=loaded
ActiveState=%s
CanStart=yes
CanStop=yes
FragmentPath=/run/user/1001/systemd/generator/photos.service
SourcePath=/home/alice/.config/containers/systemd/photos.container
ExecStart={ path=/usr/bin/podman ; argv[]=/usr/bin/podman run --name=photos registry.example.test/photos:stable ; ignore_errors=no }
`, active)), nil
			case program == "systemctl" && len(args) >= 3 && slices.Equal(args[len(args)-3:], []string{"stop", "--", unit}):
				stops++
				return nil, nil
			default:
				t.Fatalf("unexpected Quadlet command: %s %q", program, args)
				return nil, nil
			}
		},
	}
	if _, err := runtime.Handle(context.Background(), Request{
		Operation: "action", Context: "photos", Kind: "containers", ID: id, Action: "stop",
	}); err != nil || stops != 1 {
		t.Fatalf("Quadlet stop should verify the exact service and absent recreated container: %v, %d stops", err, stops)
	}
}
