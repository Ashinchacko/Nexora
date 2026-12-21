package podman

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
)

func TestResourceRemovalRequiresKnownUsageAndLeavesVolumesAlone(t *testing.T) {
	id := strings.Repeat("e", 64)
	owner := Context{ID: "photos", Owner: "media", UID: 1001, ManageResources: true}
	for _, scenario := range []struct {
		name, code               string
		occupied, inventoryError bool
	}{
		{name: "unused"},
		{name: "occupied", code: "forbidden", occupied: true},
		{name: "unverified", code: "forbidden", inventoryError: true},
	} {
		t.Run(scenario.name, func(t *testing.T) {
			removed := false
			runtime := Runtime{Contexts: []Context{owner}, Installed: func() bool { return true },
				Run: func(_ context.Context, received Context, program string, args ...string) ([]byte, error) {
					if received.UID != owner.UID || program != "podman" {
						t.Fatalf("wrong runtime user or executable: %v %q", received, program)
					}
					switch {
					case slices.Equal(args, []string{"images", "--no-trunc", "--digests", "--format", "json"}):
						if removed {
							return []byte("[]"), nil
						}
						return []byte(`[{"Id":"` + id + `","Names":["docker.io/library/alpine:latest"]}]`), nil
					case len(args) > 0 && args[0] == "ps":
						if scenario.inventoryError {
							return nil, errors.New("cannot determine reference")
						}
						if scenario.occupied {
							return []byte(`[{"Id":"` + strings.Repeat("c", 64) + `","ImageID":"sha256:` + id + `"}]`), nil
						}
						return []byte("[]"), nil
					case slices.Equal(args, []string{"image", "rm", "--", id}):
						removed = true
						return nil, nil
					default:
						t.Fatalf("unexpected argv: %q", args)
						return nil, nil
					}
				},
			}
			result, err := runtime.Handle(t.Context(), Request{Operation: "action", Context: owner.ID,
				Kind: "images", ID: id, Action: "remove"})
			if scenario.code != "" {
				requireRuntimeCode(t, err, scenario.code)
				if removed {
					t.Fatal("unsafe image removal")
				}
			} else if err != nil || result.(Resource).State != "removed" || !removed {
				t.Fatalf("confirmed removal = %#v, %v", result, err)
			}
		})
	}
}

func TestComposeResourcesNeverOfferIndividualMutations(t *testing.T) {
	owner := Context{ID: "photos", Owner: "media", UID: 1001, ManageResources: true}
	row := containerRow{
		ID: strings.Repeat("d", 64), State: "running", Names: []string{"photos"},
		Labels: map[string]string{"com.docker.compose.project": "photo-stack"},
	}
	if item := containerResource(owner, row, nil, true); len(item.Actions) != 0 {
		t.Fatalf("Compose container has actions %v", item.Actions)
	}
	row.Labels = nil
	if item := containerResource(owner, row, nil, true); !slices.Contains(item.Actions, "pause") {
		t.Fatalf("independent container lacks pause: %v", item.Actions)
	}
}

func TestRegistryPullRejectsOptionsAndNonRegistryReferences(t *testing.T) {
	for _, value := range []string{"--tls-verify=false", "oci:/tmp/image", "alpine", "docker.io/lab/../test:edge",
		"docker.io/lab/a@sha256:broken", "https://user:secret@registry.example/image:latest"} {
		if qualifiedPullReference(value) {
			t.Errorf("unsafe pull reference %q was accepted", value)
		}
	}
	if !qualifiedPullReference("quay.io/project/example:release") {
		t.Fatal("valid qualified image was rejected")
	}
}
