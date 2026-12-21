package podman

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"testing"
)

func TestRegistryDigestSelectsPlatformInsteadOfIndexDigest(t *testing.T) {
	repo := "ghcr.io/example/image"
	local := "sha256:" + strings.Repeat("a", 64)
	larger := "sha256:" + strings.Repeat("b", 64)
	body := func(digest string) []byte {
		return fmt.Appendf(nil, `{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"digest":%q}}`, digest)
	}
	want := body(local)
	selected := fmt.Sprintf("sha256:%x", sha256.Sum256(want))
	other := fmt.Sprintf("sha256:%x", sha256.Sum256(body(larger)))
	index := fmt.Appendf(nil, `{"schemaVersion":2,"manifests":[
		{"digest":%q,"platform":{"os":"linux","architecture":"arm64","variant":"v8"}},
		{"digest":%q,"platform":{"os":"linux","architecture":"amd64"}}]}`, other, selected)
	owner := Context{Owner: "test", UID: 1001}
	r := Runtime{Run: func(_ context.Context, got Context, program string, args ...string) ([]byte, error) {
		if got.UID != owner.UID || program != "skopeo" || !slices.Contains(args, "--tls-verify=true") ||
			!slices.Contains(args, "--raw") {
			t.Fatalf("unexpected manifest command: %s %v", program, args)
		}
		switch args[len(args)-1] {
		case "docker://" + repo + ":latest":
			return index, nil
		case "docker://" + repo + "@" + selected:
			return want, nil
		default:
			t.Fatalf("unexpected manifest reference: %v", args)
			return nil, unavailable()
		}
	}}
	got, err := r.registryDigest(t.Context(), owner, repo+":latest", repo, imagePlatform{OS: "linux", Architecture: "amd64"})
	if err != nil || got != local {
		t.Fatalf("wrong platform digest: %q %v", got, err)
	}
}

func TestRegistryRejectsSingleManifestForDifferentPlatform(t *testing.T) {
	config := []byte(`{"os":"linux","architecture":"arm64","variant":"v8"}`)
	manifest := fmt.Appendf(nil, `{"schemaVersion":2,"config":{"digest":"sha256:%x"}}`, sha256.Sum256(config))
	r := Runtime{Run: func(_ context.Context, _ Context, _ string, args ...string) ([]byte, error) {
		if slices.Contains(args, "--config") {
			want := fmt.Sprintf("docker://quay.io/owner/image@sha256:%x", sha256.Sum256(manifest))
			if args[len(args)-1] != want {
				t.Fatalf("configuration request was not pinned: %v", args)
			}
			return config, nil
		}
		return manifest, nil
	}}
	if _, err := r.registryDigest(t.Context(), Context{UID: 1000}, "quay.io/owner/image:latest",
		"quay.io/owner/image", imagePlatform{OS: "linux", Architecture: "amd64"}); err == nil {
		t.Fatal("accepted a platform-mismatched update")
	}
}

func TestDigestOnlyImmichUsesVerifiedOCIReleaseMetadata(t *testing.T) {
	metadata := []byte(`{"os":"linux","architecture":"amd64"}`)
	config := fmt.Sprintf("sha256:%x", sha256.Sum256(metadata))
	manifest := fmt.Appendf(nil, `{"schemaVersion":2,"config":{"digest":%q}}`, config)
	pin := fmt.Sprintf("sha256:%x", sha256.Sum256(manifest))
	for _, scenario := range []struct {
		name, remote, state string
		mismatch            bool
	}{
		{name: "current", remote: "v4.0.0", state: "up_to_date"},
		{name: "candidate", remote: "v4.1.0", state: "available"},
		{name: "digest mismatch", remote: "v4.0.0", state: "unknown", mismatch: true},
		{name: "release unavailable", state: "registry_unavailable"},
	} {
		t.Run(scenario.name, func(t *testing.T) {
			item := Update{State: "manual_required", Images: []RegistryImage{
				{Image: immichServerRepo + "@" + pin, CurrentDigest: config},
			}}
			r := Runtime{Run: func(_ context.Context, _ Context, program string, args ...string) ([]byte, error) {
				switch program {
				case "podman":
					return fmt.Appendf(nil, `[{"Id":%q,"Os":"linux","Architecture":"amd64","Labels":{"org.opencontainers.image.version":"v4.0.0"}}]`,
						strings.TrimPrefix(config, "sha256:")), nil
				case "skopeo":
					if slices.Contains(args, "--config") {
						return metadata, nil
					}
					if scenario.mismatch {
						return []byte(`{}`), nil
					}
					return manifest, nil
				case "curl":
					if scenario.remote == "" {
						return nil, unavailable()
					}
					return fmt.Appendf(nil, `{"tag_name":%q}`, scenario.remote), nil
				default:
					t.Fatalf("unexpected command %s %v", program, args)
					return nil, invalid()
				}
			}}
			ok := r.immichRelease(t.Context(), Context{UID: 1000}, &item)
			if item.State != scenario.state || ok != (scenario.state == "up_to_date" || scenario.state == "available") ||
				item.CanApply {
				t.Fatalf("invalid Immich check: %+v, success %t", item, ok)
			}
		})
	}
}

func TestRegistryScanGroupsPinnedImmichReleaseAndSurfacesFailedRegistry(t *testing.T) {
	owner := Context{ID: "media", Owner: "alice", UID: 1000}
	id := func(char string) string { return strings.Repeat(char, 64) }
	rows := []containerRow{
		{ID: id("a"), Names: []string{"immich-server"}, Image: immichServerImage + "v4.2.0@sha256:" + id("d"), ImageID: id("d"),
			Labels: map[string]string{immichApplicationLabel: "immich", composeProjectLabel: "nexora-immich"}},
		{ID: id("b"), Names: []string{"postgres"}, Image: "docker.io/library/postgres:18@sha256:" + id("d"), ImageID: id("d"),
			Labels: map[string]string{immichApplicationLabel: "immich", composeProjectLabel: "nexora-immich"}},
		{ID: id("c"), Names: []string{"standalone"}, Image: "quay.io/example/demo:latest", ImageID: id("d")},
	}
	r := Runtime{Run: func(_ context.Context, got Context, program string, args ...string) ([]byte, error) {
		if got.UID != owner.UID {
			t.Errorf("registry scan did not use the authorized owner")
		}
		switch program {
		case "podman":
			if args[0] == "ps" {
				return json.Marshal(rows)
			}
			return []byte(`[{"Architecture":"amd64","Os":"linux"}]`), nil
		case "skopeo":
			if args[len(args)-1] != "docker://quay.io/example/demo:latest" {
				t.Errorf("pinned image should not be inspected by mutable tag: %v", args)
			}
			return nil, unavailable()
		case "curl":
			if args[len(args)-1] != immichReleaseAPI {
				t.Errorf("unexpected release API: %v", args)
			}
			return []byte(`{"tag_name":"v4.10.0","draft":false,"prerelease":false}`), nil
		default:
			t.Errorf("unexpected command %s %v", program, args)
			return nil, invalid()
		}
	}}
	result, err := r.registryScan(t.Context(), owner)
	if err != nil || result.Complete || len(result.Items) != 2 {
		t.Fatalf("wrong inventory result: %+v %v", result, err)
	}
	immich, standalone := result.Items[0], result.Items[1]
	if immich.Name != "Immich" || immich.State != "available" || immich.CanApply || len(immich.Images) != 2 ||
		immich.InstalledVersion != "v4.2.0" || immich.AvailableVersion != "v4.10.0" {
		t.Fatalf("wrong grouped release: %+v", immich)
	}
	if standalone.State != "registry_unavailable" || standalone.CanApply {
		t.Fatalf("wrong unavailable result: %+v", standalone)
	}
}
