package podman

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
)

type updateFixture struct {
	t             *testing.T
	oldID         string
	newID         string
	oldImage      string
	newImage      string
	image         string
	version       string
	dryReport     string
	applyReport   string
	dryFailure    bool
	shared        bool
	foreignDryRow bool
	updated       bool
	dryChecks     int
	applyCalls    int
	lowSpace      bool
	progress      []string
}

func newUpdateFixture(t *testing.T) *updateFixture {
	t.Helper()
	return &updateFixture{
		t: t, oldID: strings.Repeat("a", 64), newID: strings.Repeat("b", 64),
		oldImage: strings.Repeat("c", 64), newImage: strings.Repeat("d", 64),
		image: "registry.example.test/photo-web:stable", version: "podman version 6.2.1\n",
		dryReport: "pending", applyReport: "true",
	}
}

func (fixture *updateFixture) invoke(operation string) (Update, error) {
	fixture.t.Helper()
	runtime := Runtime{
		Contexts: []Context{
			{ID: "photos", Owner: "alice", UID: 1001, UpdateServices: []string{"photos.service"}},
		},
		Installed: func() bool { return true },
		Run:       fixture.run,
		Progress:  func(_ context.Context, stage string) { fixture.progress = append(fixture.progress, stage) },
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	result, err := runtime.Handle(ctx, Request{Operation: operation, Context: "photos", Kind: "containers", ID: fixture.oldID})
	if row, ok := result.(Update); ok {
		return row, err
	}
	return Update{}, err
}

func (fixture *updateFixture) run(_ context.Context, owner Context, program string, args ...string) ([]byte, error) {
	fixture.t.Helper()
	if owner.ID != "photos" || owner.UID != 1001 {
		fixture.t.Fatalf("update escaped owner context: %+v", owner)
	}
	switch {
	case program == "podman" && slices.Equal(args, []string{"--version"}):
		return []byte(fixture.version), nil
	case program == "podman" && slices.Equal(args, []string{"auto-update", "--help"}):
		return []byte("--filter --dry-run --rollback --tls-verify"), nil
	case program == "podman" && slices.Equal(args, []string{"info", "--format", "{{.Store.GraphRoot}}"}):
		return []byte("/home/alice/.local/share/containers/storage\n"), nil
	case program == "podman" && slices.Equal(args, []string{"image", "inspect", "--format", "{{.Size}}", "--", fixture.oldImage}):
		return []byte("104857600\n"), nil
	case program == "df" && slices.Equal(args, []string{"--block-size=1", "--output=avail", "--", "/home/alice/.local/share/containers/storage"}):
		if fixture.lowSpace {
			return []byte("Avail\n1024\n"), nil
		}
		return []byte("Avail\n1073741824\n"), nil
	case program == "podman" && len(args) == 4 && slices.Equal(args[:3], []string{"container", "inspect", "--"}):
		id, imageID := fixture.oldID, fixture.oldImage
		if fixture.updated {
			id, imageID = fixture.newID, fixture.newImage
		}
		if id != args[3] {
			return nil, errors.New("container missing")
		}
		return []byte(fmt.Sprintf(`[{"Id":%q,"Name":"photos","Image":%q,"ImageName":%q,
			"State":{"Running":true,"Status":"running","Health":{"Status":"healthy"}},
			"Config":{"Labels":{"PODMAN_SYSTEMD_UNIT":"photos.service","io.containers.autoupdate":"registry"},
				"Healthcheck":{"Test":["CMD","health"]}}}]`, id, imageID, fixture.image)), nil
	case program == "podman" && slices.Equal(args, []string{"ps", "--all", "--no-trunc", "--pod", "--format", "json"}):
		id, imageID := fixture.oldID, fixture.oldImage
		if fixture.updated {
			id, imageID = fixture.newID, fixture.newImage
		}
		rows := []string{fmt.Sprintf(`{"Id":%q,"Names":["photos"],"ImageID":%q,"Image":%q,
			"State":"running","Labels":{"PODMAN_SYSTEMD_UNIT":"photos.service"}}`, id, imageID, fixture.image)}
		if fixture.shared {
			rows = append(rows, fmt.Sprintf(`{"Id":%q,"Names":["other"],"ImageID":%q,"Image":%q}`,
				strings.Repeat("e", 64), imageID, fixture.image))
		}
		return []byte("[" + strings.Join(rows, ",") + "]"), nil
	case program == "podman" && len(args) > 0 && args[0] == "auto-update":
		pos := slices.Index(args, "--filter")
		if pos < 0 || pos+1 >= len(args) || args[pos+1] != "id="+fixture.oldID &&
			args[pos+1] != "id=^"+fixture.oldID+"$" || !slices.Contains(args, "--tls-verify=true") {
			fixture.t.Fatalf("update must send exactly one verified immutable target and enforce TLS: %q", args)
		}
		if slices.Contains(args, "--dry-run") {
			fixture.dryChecks++
			if fixture.dryFailure {
				return nil, errors.New("registry fixture unavailable")
			}
			if fixture.foreignDryRow {
				return fixture.report(fixture.newID, fixture.dryReport), nil
			}
			return fixture.report(fixture.oldID, fixture.dryReport), nil
		}
		fixture.applyCalls++
		if !slices.Contains(args, "--rollback=true") {
			fixture.t.Fatalf("apply did not request native rollback: %q", args)
		}
		fixture.updated = fixture.applyReport == "true"
		return fixture.report(fixture.oldID, fixture.applyReport), nil
	case program == "systemctl" && !slices.Contains(args, "--user"):
		fixture.t.Fatalf("rootless update accessed the system manager")
	case program == "systemctl" && slices.Contains(args, "list-units"):
		return []byte(`[{"unit":"photos.service","load":"loaded"}]`), nil
	case program == "systemctl" && slices.Contains(args, "list-unit-files"):
		return []byte(`[{"unit_file":"photos.service"}]`), nil
	case program == "systemctl" && slices.Contains(args, "show") && args[len(args)-1] == "photos.service":
		timestamp := 100
		if fixture.updated {
			timestamp = 200
		}
		return []byte(fmt.Sprintf(`Id=photos.service
LoadState=loaded
ActiveState=active
CanStart=yes
CanStop=yes
ActiveEnterTimestampMonotonic=%d
FragmentPath=/run/user/1001/systemd/generator/photos.service
SourcePath=/home/alice/.config/containers/systemd/photos.container
ExecStart={ path=/usr/bin/podman ; argv[]=/usr/bin/podman run --name=photos %s ; ignore_errors=no }
`, timestamp, fixture.image)), nil
	default:
		fixture.t.Fatalf("unexpected update command: %s %q", program, args)
	}
	return nil, nil
}

func (fixture *updateFixture) report(id, state string) []byte {
	return []byte(fmt.Sprintf(`[{"ContainerID":%q,"ContainerName":"photos","Image":%q,
		"Policy":"registry","Unit":"photos.service","Updated":%q}]`, id, fixture.image, state))
}

func TestUpdateCheckDistinguishesVersionsRegistryFailuresAndUnsupportedDeployments(t *testing.T) {
	for name, caseData := range map[string]struct {
		configure func(*updateFixture)
		want      string
		canApply  bool
		dryChecks int
	}{
		"eligible":         {func(*updateFixture) {}, "available", true, 1},
		"up to date":       {func(f *updateFixture) { f.dryReport = "false" }, "up_to_date", false, 1},
		"registry failure": {func(f *updateFixture) { f.dryFailure = true }, "registry_unavailable", false, 1},
		"unknown report":   {func(f *updateFixture) { f.foreignDryRow = true }, "unknown", false, 1},
		"unsupported CLI":  {func(f *updateFixture) { f.version = "podman version 5.8.9\n" }, "manual_required", false, 0},
		"pinned reference": {func(f *updateFixture) { f.image += "@sha256:" + f.oldImage }, "manual_required", false, 0},
		"shared image":     {func(f *updateFixture) { f.shared = true }, "available", false, 1},
	} {
		t.Run(name, func(t *testing.T) {
			fixture := newUpdateFixture(t)
			caseData.configure(fixture)
			result, err := fixture.invoke("update_check")
			if err != nil || result.State != caseData.want || result.CanApply != caseData.canApply ||
				fixture.dryChecks != caseData.dryChecks || fixture.applyCalls != 0 {
				t.Fatalf("unexpected check state %+v, err %v, dry=%d, applied=%d", result, err, fixture.dryChecks, fixture.applyCalls)
			}
		})
	}
}

func TestUpdateApplyOnlyReportsSuccessAfterExactPostUpdateHealth(t *testing.T) {
	fixture := newUpdateFixture(t)
	result, err := fixture.invoke("update_apply")
	if err != nil || result.State != "up_to_date" || result.ImageID != fixture.newImage || result.CanApply ||
		fixture.dryChecks != 1 || fixture.applyCalls != 1 {
		t.Fatalf("verified apply = %+v, %v, dry=%d, applied=%d", result, err, fixture.dryChecks, fixture.applyCalls)
	}
	want := []string{"checking", "downloading_and_restarting", "checking_health"}
	if !slices.Equal(fixture.progress, want) {
		t.Errorf("job stages = %v, want %v", fixture.progress, want)
	}
}

func TestUpdateApplyFailsClosedForSharedTargetsAndUnverifiedRollbacks(t *testing.T) {
	shared := newUpdateFixture(t)
	shared.shared = true
	_, err := shared.invoke("update_apply")
	requireRuntimeCode(t, err, "forbidden")
	if shared.applyCalls != 0 {
		t.Fatal("shared image reached an apply command")
	}

	failed := newUpdateFixture(t)
	failed.applyReport = "failed"
	row, err := failed.invoke("update_apply")
	requireRuntimeCode(t, err, "conflict")
	if failed.applyCalls != 1 || row.State == "up_to_date" || row.ImageID == failed.newImage {
		t.Fatalf("failed native update was not reported accurately: %+v", row)
	}
}

func TestUpdateApplyRequiresSpaceBeforeChangingTheWorkload(t *testing.T) {
	fixture := newUpdateFixture(t)
	fixture.lowSpace = true
	_, err := fixture.invoke("update_apply")
	requireRuntimeCode(t, err, "conflict")
	if fixture.applyCalls != 0 {
		t.Fatal("update reached container replacement without verifying storage capacity")
	}
}

func TestQuadletUpdateAllowsOnlyVendorNetworkReadinessHelper(t *testing.T) {
	workload := serviceUnit{NetworkWait: true}
	helper := serviceUnit{ID: rootlessNetworkWait, Load: "loaded", Fragment: "/usr/lib/systemd/user/" + rootlessNetworkWait}
	if !verifiedNetworkWait(workload, []serviceUnit{helper}) {
		t.Fatal("standard Quadlet readiness helper blocked an otherwise eligible update")
	}
	helper.DropIns = "/home/alice/.config/systemd/user/override.conf"
	if verifiedNetworkWait(workload, []serviceUnit{helper}) || verifiedNetworkWait(workload, nil) {
		t.Fatal("unverified readiness helper did not block the update")
	}
}
