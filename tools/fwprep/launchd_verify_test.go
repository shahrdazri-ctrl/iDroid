// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestRepairMissingAccountJobs(t *testing.T) {
	for _, kind := range []string{"missing", "endpoints", "program", "arguments", "disabled", "user",
		"device-requirements", "excluded-device", "session", "store-socket", "store-environment",
		"missing-devicecheck", "stale-agent", "unrelated"} {
		t.Run(kind, func(t *testing.T) {
			root := t.TempDir()
			xpc := filepath.Join(root, "System/Library/xpc")
			if err := os.MkdirAll(xpc, 0o755); err != nil {
				t.Fatal(err)
			}
			cache := filepath.Join(xpc, "launchd.plist")
			job := map[string]any{"Label": "com.apple.appstored", "ProgramArguments": []any{"fixture", "-service"},
				"Program": "/usr/libexec/fixture", "MachServices": map[string]any{"fixture.store": true},
				"_LimitLoadFromDeviceTree": []any{"excluded"}, "LimitLoadToSessionType": "System",
				"Sockets":              map[string]any{"fixture": map[string]any{"SockPathName": "/tmp/fixture"}},
				"EnvironmentVariables": map[string]any{"MODE": "store"}}
			device := map[string]any{"Label": "com.apple.devicecheckd", "Program": "/usr/libexec/fixture-dc",
				"MachServices": map[string]any{"fixture.device": true}, "UserName": "mobile",
				"_LimitLoadToDeviceTree": map[string]any{"fixture": true}}
			agent := map[string]any{"Label": "fixture.agent",
				"ProgramArguments": []any{appCryptexPrefix + "usr/libexec/AuthenticationServicesAgent"}}
			jobs := map[string]any{"store": job, "device": device, "agent": agent,
				"other": map[string]any{"Label": "example.native"}}
			if err := writePlist(cache, map[string]any{"LaunchDaemons": jobs}); err != nil {
				t.Fatal(err)
			}
			if err := pruneLaunchdCache(root); err != nil {
				t.Fatal(err)
			}
			live, ok := binaryLaunchdJobs(cache)
			if !ok {
				t.Fatal("initial cache")
			}
			switch kind {
			case "missing":
				delete(live, "store")
			case "endpoints":
				delete(live["store"].(map[string]any), "MachServices")
			case "program":
				live["store"].(map[string]any)["Program"] = "/usr/libexec/wrong"
			case "arguments":
				live["store"].(map[string]any)["ProgramArguments"] = []any{"fixture"}
			case "disabled":
				live["store"].(map[string]any)["Disabled"] = true
			case "user":
				delete(live["device"].(map[string]any), "UserName")
			case "device-requirements":
				delete(live["device"].(map[string]any), "_LimitLoadToDeviceTree")
			case "excluded-device":
				delete(live["store"].(map[string]any), "_LimitLoadFromDeviceTree")
			case "session":
				live["store"].(map[string]any)["LimitLoadToSessionType"] = "other"
			case "store-socket":
				delete(live["store"].(map[string]any), "Sockets")
			case "store-environment":
				delete(live["store"].(map[string]any), "EnvironmentVariables")
			case "missing-devicecheck":
				delete(live, "device")
			case "stale-agent":
				live["agent"] = agent
			case "unrelated":
				live["added"] = map[string]any{"Label": "example.extra"}
			}
			if err := writePlist(cache, map[string]any{"LaunchDaemons": live}); err != nil {
				t.Fatal(err)
			}
			if !validBinaryPlist(cache) {
				t.Fatal("a syntactically valid, changed table must reach the semantic check")
			}
			if kind == "stale-agent" || kind == "excluded-device" {
				// A previous build could mark these incomplete jobs as checked.
				raw, err := os.ReadFile(cache)
				if err != nil {
					t.Fatal(err)
				}
				old := launchdPruneStamp(root) + launchdChecksum(raw)
				if kind == "excluded-device" {
					old = "jobs-v2\n" + old
				}
				if err := os.WriteFile(filepath.Join(xpc, ".launchd.checked"), []byte(old), 0644); err != nil {
					t.Fatal(err)
				}
			}
			for range 2 {
				if err := pruneLaunchdCache(root); err != nil {
					t.Fatal(err)
				}
				got, ok := binaryLaunchdJobs(cache)
				if !ok || !reflect.DeepEqual(got["store"], job) {
					t.Fatal("store service missing or changed")
				}
				if !reflect.DeepEqual(got["device"], device) {
					t.Fatal("DeviceCheck service or its device restrictions changed")
				}
				if _, stale := got["agent"]; stale {
					t.Fatal("registered a missing authentication agent on an offline root")
				}
				if kind == "unrelated" && got["added"] == nil {
					t.Fatal("lost unrelated job")
				}
			}
			original, ok := binaryLaunchdJobs(cache + ".orig")
			if !ok || !reflect.DeepEqual(jobs, original) {
				t.Fatal("rewrote original firmware table")
			}
		})
	}
}

func TestAccountJobsRespectOfflineRoots(t *testing.T) {
	original := map[string]any{"auth": map[string]any{
		"Label": "fixture.auth", "ProgramArguments": []any{appCryptexPrefix + "usr/libexec/AuthenticationServicesAgent"},
	}}
	if !intactAccountJobs(nil, original, false) || intactAccountJobs(nil, original, true) ||
		intactAccountJobs(original, original, false) || !intactAccountJobs(original, original, true) {
		t.Fatal("authentication agent availability did not follow the App cryptex")
	}
}

func TestNativeStoreDownloadJobs(t *testing.T) {
	const event = "com.apple.nsurlsessiond-events"
	events := map[string]any{"fixture.completion": map[string]any{"UserInitiated": true}}
	services := map[string]any{"fixture.store": map[string]any{"ResetAtClose": true}}
	for _, label := range []string{"com.apple.appstored", "com.apple.itunesstored", "com.apple.jetpackassetd",
		"com.apple.storekitd", "com.apple.nsurlsessiond", "com.apple.installcoordinationd", "com.apple.mobile.installd"} {
		t.Run(label, func(t *testing.T) {
			root := t.TempDir()
			xpc := filepath.Join(root, "System/Library/xpc")
			if err := os.MkdirAll(xpc, 0o755); err != nil {
				t.Fatal(err)
			}
			job := map[string]any{"Label": label, "Program": "/usr/libexec/fixture", "MachServices": services,
				"RunAtLoad": true, "KeepAlive": true, "_LimitLoadToDeviceTree": "fixture.hardware",
				"LaunchEvents": map[string]any{event: events, "com.apple.xpc.activity": map[string]any{"other": true}}}
			cache := filepath.Join(xpc, "launchd.plist")
			original := map[string]any{"service": job, "other": map[string]any{"Label": "fixture.other"}}
			if err := writePlist(cache, map[string]any{"LaunchDaemons": original}); err != nil {
				t.Fatal(err)
			}
			if err := pruneLaunchdCache(root); err != nil {
				t.Fatal(err)
			}
			live, _ := binaryLaunchdJobs(cache)
			want := map[string]any{"Label": label, "Program": job["Program"], "MachServices": services,
				"_LimitLoadToDeviceTree": "fixture.hardware"}
			switch label {
			case "com.apple.appstored", "com.apple.itunesstored", "com.apple.jetpackassetd", "com.apple.storekitd":
				want["LaunchEvents"] = map[string]any{event: events}
			}
			if !reflect.DeepEqual(live["service"], want) {
				t.Error("native completion policy or original requirements lost")
			}
			// A valid plist on the next boot can still be missing the
			// callback or the transfer and installation service itself.
			if want["LaunchEvents"] != nil {
				delete(live["service"].(map[string]any), "LaunchEvents")
			} else {
				delete(live, "service")
			}
			if err := writePlist(cache, map[string]any{"LaunchDaemons": live}); err != nil {
				t.Fatal(err)
			}
			for range 2 {
				if err := pruneLaunchdCache(root); err != nil {
					t.Fatal(err)
				}
				got, _ := binaryLaunchdJobs(cache)
				if !reflect.DeepEqual(got["service"], want) {
					t.Fatal("incomplete transfer job not repaired from the original")
				}
			}
			if got, _ := binaryLaunchdJobs(cache + ".orig"); !reflect.DeepEqual(got, original) {
				t.Fatal("changed the recovery table")
			}
		})
	}
}

func TestNativeStoreDownloadScope(t *testing.T) {
	for _, tc := range []struct {
		name      string
		watch, tv bool
		label     string
		events    any
	}{
		{"watch", true, false, "com.apple.appstored", map[string]any{"example": true}},
		{"tv", false, true, "com.apple.appstored", map[string]any{"example": true}},
		{"other", false, false, "example.other", map[string]any{"example": true}},
		{"empty", false, false, "com.apple.storekitd", map[string]any{}},
		{"malformed", false, false, "com.apple.itunesstored", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			job := map[string]any{"Label": tc.label, "LaunchEvents": map[string]any{
				"com.apple.nsurlsessiond-events": tc.events}}
			jobs := map[string]any{"fixture": job}
			pruneLaunchdDocWith(map[string]any{"LaunchDaemons": jobs}, tc.watch, true, tc.tv)
			if jobs["fixture"] != nil && job["LaunchEvents"] != nil {
				t.Fatal("unexpected download wakeup")
			}
		})
	}
}

// Exercise the same warm path as fwprep job on a generated table. No firmware
// entries, device keys or account data are needed for the benchmark.
func BenchmarkWarmLaunchd(b *testing.B) {
	root := b.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		b.Fatal(err)
	}
	jobs := map[string]any{}
	for i := range 1600 {
		label := fmt.Sprintf("example.fixture.%04d", i)
		jobs["/System/Library/LaunchDaemons/"+label+".plist"] = map[string]any{
			"Label": label, "Program": "/usr/libexec/" + label,
			"MachServices": map[string]any{label + ".lookup": true, label + ".report": true},
			"UserName":     "mobile", "RunAtLoad": true, "KeepAlive": true,
		}
	}
	if err := writePlist(filepath.Join(xpc, "launchd.plist"), map[string]any{"LaunchDaemons": jobs}); err != nil {
		b.Fatal(err)
	}
	if err := pruneLaunchdCache(root); err != nil {
		b.Fatal(err)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for range b.N {
		if err := pruneLaunchdCache(root); err != nil {
			b.Fatal(err)
		}
	}
}
