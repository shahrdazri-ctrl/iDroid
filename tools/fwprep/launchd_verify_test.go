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
	for _, kind := range []string{"missing", "endpoints", "program", "missing-devicecheck", "unrelated"} {
		t.Run(kind, func(t *testing.T) {
			root := t.TempDir()
			xpc := filepath.Join(root, "System/Library/xpc")
			if err := os.MkdirAll(xpc, 0o755); err != nil {
				t.Fatal(err)
			}
			cache := filepath.Join(xpc, "launchd.plist")
			job := map[string]any{"Label": "com.apple.appstored",
				"Program": "/usr/libexec/fixture", "MachServices": map[string]any{"fixture.store": true}}
			device := map[string]any{"Label": "com.apple.devicecheckd", "Program": "/usr/libexec/fixture-dc",
				"MachServices": map[string]any{"fixture.device": true}, "UserName": "mobile",
				"_LimitLoadToDeviceTree": map[string]any{"fixture": true}}
			jobs := map[string]any{"store": job, "device": device, "other": map[string]any{"Label": "example.native"}}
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
			case "missing-devicecheck":
				delete(live, "device")
			case "unrelated":
				live["added"] = map[string]any{"Label": "example.extra"}
			}
			if err := writePlist(cache, map[string]any{"LaunchDaemons": live}); err != nil {
				t.Fatal(err)
			}
			if !validBinaryPlist(cache) {
				t.Fatal("a syntactically valid, changed table must reach the semantic check")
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
	if !intactAccountJobs(nil, original, false) || intactAccountJobs(nil, original, true) {
		t.Fatal("authentication agent availability did not follow the App cryptex")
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
