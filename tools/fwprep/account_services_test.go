// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestAccountClientPolicies(t *testing.T) {
	for _, test := range []struct {
		name      string
		watch, tv bool
	}{{"phone", false, false}, {"watch", true, false}, {"tv", false, true}} {
		t.Run(test.name, func(t *testing.T) {
			db := t.TempDir()
			file := filepath.Join(db, "disabled.plist")
			jobs := map[string]any{}
			overrides := map[string]any{"fixture.user.disabled": true}
			want := map[string]any{}
			for _, label := range iosAccountClients {
				overrides[label] = true
				services := map[string]any{label + ".fixture": map[string]any{"ResetAtClose": true}}
				jobs[label] = map[string]any{"Label": label, "MachServices": services, "UserName": "mobile",
					"RunAtLoad": true, "KeepAlive": true, "LaunchEvents": map[string]any{},
					"StartInterval": 30, "StartCalendarInterval": map[string]any{"Minute": 12},
					"WatchPaths": []string{"/tmp/a"}, "QueueDirectories": []string{"/tmp/b"}, "StartOnMount": true}
				if !test.tv && !test.watch {
					want[label] = map[string]any{"Label": label, "UserName": "mobile",
						"MachServices": map[string]any{label + ".fixture": map[string]any{"ResetAtClose": true}}}
				}
			}
			// The locatord request loop must not be reintroduced by account changes.
			jobs["com.apple.icloud.fmflocatord"] = map[string]any{"Label": "com.apple.icloud.fmflocatord"}
			if err := writePlist(file, overrides); err != nil {
				t.Fatal(err)
			}
			if err := disableDaemonsBut(db, test.watch, test.tv, nil); err != nil {
				t.Fatal(err)
			}
			raw, err := os.ReadFile(file)
			if err != nil {
				t.Fatal(err)
			}
			var disabled map[string]any
			if _, err := plist.Unmarshal(raw, &disabled); err != nil {
				t.Fatal(err)
			}
			if disabled["fixture.user.disabled"] != true || disabled["com.apple.icloud.fmflocatord"] != true {
				t.Fatal("unrelated disabled jobs changed")
			}
			for _, label := range iosAccountClients {
				if (disabled[label] == true) != (test.watch || test.tv) {
					t.Errorf("unexpected override for %s", label)
				}
			}
			pruneLaunchdDocWith(map[string]any{"LaunchDaemons": jobs}, test.watch, true, test.tv)
			if !reflect.DeepEqual(jobs, want) {
				t.Fatalf("on-demand services differ: %v", jobs)
			}
		})
	}
}

// The guest CI job already prepares this iPhone image. Check the actual service
// registrations there without reading account databases or starting a session.
func TestInstalledAccountServices(t *testing.T) {
	root := os.Getenv("IDROID_ACCOUNT_TEST_ROOT")
	if root == "" {
		t.Skip("set IDROID_ACCOUNT_TEST_ROOT to a prepared iPhone root")
	}
	if !phoneRoot(root) || !hasAppCryptex(root) {
		t.Fatal("expected an iPhone root with AuthenticationServicesAgent")
	}
	load := func(name string) map[string]any {
		t.Helper()
		raw, err := os.ReadFile(filepath.Join(root, name))
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return doc
	}
	const cache = "System/Library/xpc/launchd.plist"
	before := load(cache + ".orig")["LaunchDaemons"].(map[string]any)
	after := load(cache)["LaunchDaemons"].(map[string]any)
	overrides := load("private/var/db/com.apple.xpc.launchd/disabled.plist")
	expected := map[string]bool{}
	for _, group := range [][]string{accountServiceLabels, iosAccountClients,
		{"com.apple.accountsd", "com.apple.amsaccountsd", "com.apple.appstored", "com.apple.itunesstored", "com.apple.jetpackassetd"}} {
		for _, label := range group {
			expected[label] = true
		}
	}
	seen := map[string]bool{}
	for key, value := range before {
		source, _ := value.(map[string]any)
		label, _ := source["Label"].(string)
		if !expected[label] && !strings.HasSuffix(jobProgram(source), "/AuthenticationServicesAgent") {
			continue
		}
		seen[label] = true
		job, _ := after[key].(map[string]any)
		if job["Label"] != label || jobProgram(job) != jobProgram(source) || overrides[label] == true ||
			!reflect.DeepEqual(job["MachServices"], source["MachServices"]) {
			t.Errorf("%s missing, disabled or changed", label)
		}
		if slices.Contains(iosAccountClients, label) {
			for _, key := range []string{"RunAtLoad", "KeepAlive", "LaunchEvents", "StartInterval",
				"StartCalendarInterval", "StartOnMount", "WatchPaths", "QueueDirectories"} {
				if job[key] != nil {
					t.Errorf("%s retained automatic trigger %s", label, key)
				}
			}
		}
	}
	for _, label := range []string{"com.apple.akd", "com.apple.appleaccountd", "com.apple.amsaccountsd", "com.apple.appstored"} {
		if !seen[label] {
			t.Errorf("expected %s in the iPhone firmware", label)
		}
	}
	t.Logf("checked %d account and store jobs", len(seen))
	for _, label := range iosAccountClients {
		if !seen[label] {
			t.Logf("%s is absent from this image", label)
		}
	}
}
