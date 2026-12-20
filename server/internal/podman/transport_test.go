package podman

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestReadPolicyPreservesDistinctExplicitRuntimeOwners(t *testing.T) {
	const policyJSON = `{
		"contexts":[
			{"id":"system","owner":"root","uid":0,"service_actions":["photos.service"]},
			{"id":"photos","owner":"alice","uid":1002,"update_services":["photos.service"]}
		]
	}`
	policy, err := ReadPolicy(strings.NewReader(policyJSON))
	if err != nil {
		t.Fatal(err)
	}
	want := []Context{
		{ID: "system", Owner: "root", UID: 0, ServiceActions: []string{"photos.service"}},
		{ID: "photos", Owner: "alice", UID: 1002, UpdateServices: []string{"photos.service"}},
	}
	if !reflect.DeepEqual(policy.Contexts, want) {
		t.Fatalf("contexts = %+v, want %+v", policy.Contexts, want)
	}
}

func TestReadPolicyRejectsAmbiguityAndUnrestrictedTargets(t *testing.T) {
	const contextJSON = `{"id":"photos","owner":"alice","uid":1002}`
	for name, policyJSON := range map[string]string{
		"unknown field":      `{"contexts":[],"allow_all":true}`,
		"second JSON value":  `{"contexts":[]} {"contexts":[]}`,
		"duplicate ID":       `{"contexts":[` + contextJSON + `,{"id":"photos","owner":"bob","uid":1003}]}`,
		"duplicate UID":      `{"contexts":[` + contextJSON + `,{"id":"archive","owner":"alice","uid":1002}]}`,
		"root UID alias":     `{"contexts":[{"id":"photos","owner":"alice","uid":0}]}`,
		"backend account":    `{"contexts":[{"id":"backend","owner":"nexora","uid":999}]}`,
		"wildcard systemd":   `{"contexts":[{"id":"photos","owner":"alice","uid":1002,"service_actions":["*.service"]}]}`,
		"short container ID": `{"contexts":[{"id":"photos","owner":"alice","uid":1002,"container_actions":["0123456789ab"]}]}`,
		"overlong file":      `{"contexts":[]}` + strings.Repeat(" ", 65536),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := ReadPolicy(strings.NewReader(policyJSON)); err == nil {
				t.Fatal("unsafe policy was accepted")
			}
		})
	}
}

type callerFunc func(context.Context, Request) (any, error)

func (f callerFunc) Handle(ctx context.Context, request Request) (any, error) {
	return f(ctx, request)
}

func startTestBroker(t *testing.T, caller Caller) SocketClient {
	t.Helper()
	path := filepath.Join(t.TempDir(), "sock")
	listener, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- ServeBroker(ctx, listener, caller) }()
	t.Cleanup(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(2 * time.Second):
			t.Error("broker did not stop after cancellation")
		}
	})
	return SocketClient{Path: path}
}

func TestBrokerRejectsNonSchemaArgumentsBeforeDispatch(t *testing.T) {
	var calls atomic.Int32
	client := startTestBroker(t, callerFunc(func(_ context.Context, _ Request) (any, error) {
		calls.Add(1)
		return Status{}, nil
	}))
	for _, raw := range []string{
		`{"operation":"status","args":["--all"]}` + "\n",
		`{"operation":"status"} {"operation":"status"}` + "\n",
		`{"operation":"status","id":"` + strings.Repeat("a", maxRequest) + `"}` + "\n",
	} {
		conn, err := net.DialTimeout("unix", client.Path, time.Second)
		if err != nil {
			t.Fatal(err)
		}
		if err := conn.SetDeadline(time.Now().Add(3 * time.Second)); err != nil {
			conn.Close()
			t.Fatal(err)
		}
		_, err = io.WriteString(conn, raw)
		if err != nil {
			conn.Close()
			t.Fatal(err)
		}
		message, err := bufio.NewReader(conn).ReadBytes('\n')
		conn.Close()
		if err != nil {
			t.Fatal(err)
		}
		var reply frame
		if err := json.Unmarshal(message, &reply); err != nil || reply.Error != "invalid_request" || len(reply.Data) != 0 {
			t.Fatalf("invalid request reply = %s, parse error = %v", message, err)
		}
	}
	if calls.Load() != 0 {
		t.Fatal("malformed local request reached the management implementation")
	}
}

func TestBrokerStreamsProgressAndSerializesMutation(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	progressSeen := make(chan string, 2)
	release := make(chan struct{})
	client := startTestBroker(t, callerFunc(func(brokerCtx context.Context, request Request) (any, error) {
		if request.Operation != "update_apply" {
			return nil, errors.New("unexpected dispatch")
		}
		ReportProgress(brokerCtx, "checking")
		select {
		case <-release:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		ReportProgress(brokerCtx, "checking_health")
		return map[string]string{"state": "completed"}, nil
	}))
	type result struct {
		data json.RawMessage
		err  error
	}
	first := make(chan result, 1)
	go func() {
		data, err := client.Call(ctx, Request{Operation: "update_apply", Context: "photos"}, func(stage string) {
			progressSeen <- stage
		})
		first <- result{data, err}
	}()
	select {
	case stage := <-progressSeen:
		if stage != "checking" {
			t.Fatalf("first stage = %s", stage)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_, busy := client.Call(ctx, Request{Operation: "action", Context: "system"}, nil)
	var operationError *Error
	if !errors.As(busy, &operationError) || operationError.Code != "conflict" {
		t.Errorf("concurrent mutation error = %v, want conflict", busy)
	}
	close(release)
	select {
	case done := <-first:
		if done.err != nil || string(done.data) != `{"state":"completed"}` {
			t.Fatalf("verified result = %s, %v", done.data, done.err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	select {
	case stage := <-progressSeen:
		if stage != "checking_health" {
			t.Fatalf("final callback = %s", stage)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}
