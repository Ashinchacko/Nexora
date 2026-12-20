package podman

import "testing"

func TestImmichComposeAssociation(t *testing.T) {
	owner := Context{UID: 1001, ID: "owner", Owner: "alice"}
	row := containerRow{ID: "test", Labels: map[string]string{
		immichApplicationLabel: "immich", composeProjectLabel: "nexora-immich",
	}}
	owner.ContainerActions = []string{row.ID}
	unit := serviceUnit{
		ID: immichComposeUnit, Load: "loaded",
		ExecStart: "{ path=/usr/local/bin/nexora-apps ; argv[]=/usr/local/bin/nexora-apps autostart ; ignore_errors=no ; }",
	}
	item := containerResource(owner, row, []serviceUnit{unit}, true)
	if item.Service != immichComposeUnit || len(item.Actions) != 0 {
		t.Fatalf("unexpected deployment association or individual management: %+v", item)
	}
	unit.DropIns = "/unexpected.conf"
	if service := immichComposeService(owner, row, []serviceUnit{unit}); service != "" {
		t.Fatalf("unrecognized service associated: %s", service)
	}
	row.Labels[composeProjectLabel] = "unrelated"
	if isImmichComposeContainer(row) {
		t.Fatal("matched an unrelated Compose project")
	}
}
