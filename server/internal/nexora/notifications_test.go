package nexora

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

func TestNotificationPersistenceEscalationAndPerAdministratorReceipts(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "nexora.db")
	store, err := OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = store.Close() }()
	// The test does not use login. Synthetic account IDs are assigned once with
	// inert verifier data to exercise database-backed receipt isolation.
	if _, err := store.db.Exec(`INSERT INTO administrators(id,username,salt,verifier)
		VALUES(1,'admin-one',X'00',X'00'),(2,'admin-two',X'00',X'00')`); err != nil {
		t.Fatal(err)
	}
	event := NotificationInput{Category: "storage", Severity: "warning", Title: "Drive warning",
		Description: "Observed an unhealthy drive.", Route: "Drive Protection", Resource: "drive-id"}
	now := time.Now()
	if err := store.incident(ctx, "drive", "1", event, true, now); err != nil {
		t.Fatal(err)
	}
	if err := store.incident(ctx, "drive", "1", event, true, now.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	first, err := store.notificationList(ctx, 1, "fake-server", nil)
	if err != nil || len(first.Events) != 1 || first.Unread != 1 || !first.Events[0].Active {
		t.Fatalf("initial notification page = %+v, %v", first, err)
	}
	id, err := strconv.ParseInt(first.Events[0].ID, 10, 64)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.notificationAction(ctx, 1, id, "dismiss"); !errors.Is(err, errNotificationRequired) {
		t.Fatalf("dismiss active warning: %v", err)
	}
	if err := store.notificationAction(ctx, 1, id, "acknowledge"); err != nil {
		t.Fatal(err)
	}
	update, err := store.notificationList(ctx, 1, "fake-server", &first.Next)
	if err != nil || len(update.Events) != 1 || !update.Events[0].Acknowledged || update.Unread != 0 {
		t.Fatalf("synced acknowledgement = %+v, %v", update, err)
	}
	other, err := store.notificationList(ctx, 2, "fake-server", &first.Next)
	if err != nil || len(other.Events) != 0 || other.Unread != 1 {
		t.Fatalf("other account = %+v, %v", other, err)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	store, err = OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	event.Severity = "critical"
	if err := store.incident(ctx, "drive", "2", event, true, now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	escalated, err := store.notificationList(ctx, 1, "fake-server", &update.Next)
	if err != nil || len(escalated.Events) != 1 || escalated.Events[0].Severity != "critical" ||
		escalated.Events[0].Acknowledged || escalated.Events[0].ID != first.Events[0].ID || escalated.Unread != 1 {
		t.Fatalf("escalated notification = %+v, %v", escalated, err)
	}
	event.Severity, event.Title = "info", "Drive recovered"
	if err := store.incident(ctx, "drive", "2", event, false, now.Add(2*time.Minute)); err != nil {
		t.Fatal(err)
	}
	recovered, err := store.notificationList(ctx, 1, "fake-server", &escalated.Next)
	if err != nil || len(recovered.Events) != 2 || recovered.Events[0].Active || recovered.Events[1].Title != "Drive recovered" {
		t.Fatalf("recovery page = %+v, %v", recovered, err)
	}
	if err := store.notificationAction(ctx, 1, 0, "read_all"); err != nil {
		t.Fatal(err)
	}
	read, err := store.notificationList(ctx, 1, "fake-server", &recovered.Next)
	if err != nil || len(read.Events) != 2 || read.Unread != 0 || !read.Events[0].Read ||
		!read.Events[1].Read || read.Events[0].Cursor == read.Events[1].Cursor {
		t.Fatalf("mark all state = %+v, %v", read, err)
	}
}

func TestNotificationAccessAndNetBirdRecovery(t *testing.T) {
	ctx := context.Background()
	store, err := OpenStore(filepath.Join(t.TempDir(), "nexora.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if err := store.ObserveConnectivity(ctx, true); err != nil {
		t.Fatal(err)
	}
	start, err := store.notificationList(ctx, 1, "x", nil)
	if err != nil || len(start.Events) != 0 {
		t.Fatalf("clean startup created an event: %+v, %v", start, err)
	}
	for _, online := range []bool{false, false, true, true} {
		if err := store.ObserveConnectivity(ctx, online); err != nil {
			t.Fatal(err)
		}
	}
	end, err := store.notificationList(ctx, 1, "x", nil)
	if err != nil || len(end.Events) != 2 || end.Events[0].Active || end.Events[1].Title != "Server connection restored" {
		t.Fatalf("connection history = %+v, %v", end, err)
	}

	mux := http.NewServeMux()
	a := api{store: store, now: time.Now}
	a.notificationRoutes(mux)
	response := httptest.NewRecorder()
	mux.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/api/v1/notifications", nil))
	if response.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized notification reads: %d", response.Code)
	}
}

func TestSustainedThresholdRequiresFreshConsecutiveSamples(t *testing.T) {
	ctx := context.Background()
	store, err := OpenStore(filepath.Join(t.TempDir(), "nexora.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	observer := notificationObserver{store: store, latch: map[string]notificationThreshold{}}
	alert := NotificationInput{Category: "health", Severity: "critical", Title: "Memory pressure", Description: "Memory pressure detected."}
	for _, bad := range []bool{true, true, false, true, true, true, true} {
		if err := observer.threshold(ctx, "memory", bad, false, alert, time.Now()); err != nil {
			t.Fatal(err)
		}
	}
	page, err := store.notificationList(ctx, 1, "x", nil)
	if err != nil || len(page.Events) != 1 || !page.Events[0].Active {
		t.Fatalf("threshold observation = %+v, %v", page, err)
	}
}
