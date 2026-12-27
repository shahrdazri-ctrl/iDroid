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
func sessionPlist(t *testing.T, root, name string) map[string]any {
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

// A controlled comparison, only in a fresh, stopped ARM64 test guest.
// Launch the original Apple service with its own hardware requirements
// and permissions. On devices without SEP this can hang
// locationd. Do not apply this to an APK or to an existing iPhone.
func TestDisposableStoreJob(t *testing.T) {
	var label string
	mode := os.Getenv("IDROID_STOCK_STORE_JOB")
	switch mode {
	case "", "0":
		t.Skip("only for the manual native store comparison")
	case "1", "stock_store_job", "store_product_firmware":
		label = "com.apple.fairplayd.H2"
	case "commcenter":
		label = "com.apple.CommCenter"
	case "adprivacyd":
		label = "com.apple.ap.adprivacyd"
	case "networkserviceproxy":
		label = "com.apple.networkserviceproxy"
	case "symptomsd":
		label = "com.apple.symptomsd"
	default:
		t.Fatal("unknown store comparison")
	}
	workspace := os.Getenv("GITHUB_WORKSPACE")
	dir := os.Getenv("IDROID_LOCAL_DIR")
	if os.Getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" || os.Getenv("GITHUB_ACTIONS") != "true" ||
		os.Getenv("RUNNER_OS") != "Linux" || os.Getenv("RUNNER_ARCH") != "ARM64" ||
		os.Getenv("IDROID_STORE_COMPOSITOR") != "1" || !filepath.IsAbs(workspace) ||
		dir != filepath.Join(workspace, "work/local") {
		t.Fatal("expected the manual iPhone compositor job")
	}
	root := filepath.Join(dir, "root")
	if real, err := filepath.EvalSymlinks(root); err != nil || real != root || !phoneRoot(root) {
		t.Fatal("expected a fresh iPhone root")
	}
	if _, err := os.Lstat(filepath.Join(root, "private/var/idroid/home-ready")); !os.IsNotExist(err) {
		t.Fatal("the guest must not have been booted")
	}
	originalStartup := mode == "store_product_firmware"
	if originalStartup && (os.Getenv("IDROID_STORE_PRODUCT") != "1" || os.Getenv("IDROID_VERIFY_STORE") != "1") {
		t.Fatal("original startup is limited to the native product check")
	}
	compareStoreService(t, root, label, originalStartup)
}

func compareStoreService(t *testing.T, root, label string, originalStartup bool) {
	t.Helper()
	const cache = "System/Library/xpc/launchd.plist"
	const db = "private/var/db/com.apple.xpc.launchd"
	original := sessionPlist(t, root, cache+".orig")["LaunchDaemons"].(map[string]any)
	doc := sessionPlist(t, root, cache)
	before := doc["LaunchDaemons"].(map[string]any)
	disabled := sessionPlist(t, root, db+"/disabled.plist")
	if disabled[label] != true {
		t.Fatal("expected that service to be disabled on a fresh root")
	}
	count := 0
	endpoints := false
	for name, raw := range original {
		job, _ := raw.(map[string]any)
		if job["Label"] == label {
			if before[name] != nil {
				t.Fatal("expected all variants to be absent on a fresh root")
			}
			count++
			endpoints = endpoints || job["MachServices"] != nil
			if !originalStartup {
				restoredOnDemand(job)
			}
			before[name] = job
		}
	}
	if count == 0 || !endpoints {
		t.Fatal("this firmware does not supply the service and its endpoints")
	}
	restored := map[string]bool{label: true}
	if originalStartup {
		// Copy the complete launchd definition. The regular restoration
		// path intentionally removes boot events and keep-alive rules.
		raw, err := plist.Marshal(doc, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		if err := writeLaunchdCache(filepath.Join(root, cache), raw); err != nil {
			t.Fatal(err)
		}
	} else if err := syncRestoredJobs(root, restored); err != nil {
		t.Fatal(err)
	}
	if err := disableDaemonsBut(filepath.Join(root, db), false, false, restored); err != nil {
		t.Fatal(err)
	}
	delete(disabled, label)
	if !reflect.DeepEqual(doc, sessionPlist(t, root, cache)) ||
		!reflect.DeepEqual(disabled, sessionPlist(t, root, db+"/disabled.plist")) {
		t.Fatal("only the selected firmware service may change")
	}
	t.Logf("registered %d firmware job(s) for %s in the disposable guest, original startup: %t", count, label, originalStartup)
}

func TestStoreServiceComparisonPreservesRequirements(t *testing.T) {
	for _, label := range []string{"com.apple.fairplayd.H2", "com.apple.CommCenter", "com.apple.ap.adprivacyd",
		"com.apple.networkserviceproxy", "com.apple.symptomsd"} {
		t.Run(label, func(t *testing.T) { checkStoreServiceRequirements(t, label, false) })
	}
	t.Run("original startup", func(t *testing.T) { checkStoreServiceRequirements(t, "com.apple.fairplayd.H2", true) })
}

func checkStoreServiceRequirements(t *testing.T, label string, originalStartup bool) {
	t.Helper()
	root := t.TempDir()
	cache := filepath.Join(root, "System/Library/xpc/launchd.plist")
	if err := os.MkdirAll(filepath.Dir(cache), 0o755); err != nil {
		t.Fatal(err)
	}
	other := map[string]any{"Label": "other"}
	job := map[string]any{"Label": label, "Program": "/fixture",
		"MachServices": map[string]any{"example": true}, "RunAtLoad": true,
		"KeepAlive":              map[string]any{"SuccessfulExit": false},
		"LaunchEvents":           map[string]any{"example": map[string]any{"wake": true}},
		"_LimitLoadToDeviceTree": []any{"required-hardware"}, "UserName": "example"}
	jobs := map[string]any{"other": other, "fixture": job}
	if label == "com.apple.CommCenter" {
		// launchd chooses between the original variants by matching
		// device tree conditions. Their label is the same.
		jobs["alternate"] = map[string]any{"Label": label, "Program": "/alternate",
			"MachServices": map[string]any{"noncellular": true}, "KeepAlive": true,
			"_LimitLoadFromDeviceTree": []any{"required-hardware"}}
	}
	for file, data := range map[string]map[string]any{
		cache + ".orig": jobs,
		cache:           {"other": other},
	} {
		if err := writePlist(file, map[string]any{"LaunchDaemons": data}); err != nil {
			t.Fatal(err)
		}
	}
	if err := disableDaemonsBut(filepath.Join(root, "private/var/db/com.apple.xpc.launchd"), false, false, nil); err != nil {
		t.Fatal(err)
	}
	compareStoreService(t, root, label, originalStartup)
	if !reflect.DeepEqual(jobs, sessionPlist(t, root, "System/Library/xpc/launchd.plist.orig")["LaunchDaemons"]) {
		t.Fatal("comparison changed the recovery copy")
	}
	if !originalStartup {
		delete(job, "RunAtLoad")
		delete(job, "KeepAlive")
		delete(job, "LaunchEvents")
	}
	after := sessionPlist(t, root, "System/Library/xpc/launchd.plist")["LaunchDaemons"].(map[string]any)
	if !reflect.DeepEqual(after["fixture"], job) {
		t.Fatal("comparison changed service requirements or startup policy")
	}
	if variant, ok := jobs["alternate"].(map[string]any); ok {
		delete(variant, "KeepAlive")
		if !reflect.DeepEqual(after["alternate"], variant) {
			t.Fatal("on-demand comparison changed alternate job requirements")
		}
	}
}

func TestInstalledAccountServices(t *testing.T) {
	root := os.Getenv("IDROID_ACCOUNT_TEST_ROOT")
	if root == "" {
		t.Skip("set IDROID_ACCOUNT_TEST_ROOT to a prepared iPhone root")
	}
	if !phoneRoot(root) || !hasAppCryptex(root) {
		t.Fatal("expected an iPhone root with AuthenticationServicesAgent")
	}
	dir := filepath.Join(root, registryDir)
	dt, _, err := readDeviceTree(filepath.Join(dir, registryTree))
	if err != nil {
		t.Fatal(err)
	}
	reg, err := readRegistry(filepath.Join(dir, registryFile))
	if err != nil {
		t.Fatal(err)
	}
	if model, _ := dt.prop("model"); cstr(model) != phoneModel || !phoneRegistryMatches(reg, dt) {
		t.Error("iPhone hardware registry disagrees with the installed device tree")
	}
	const cache = "System/Library/xpc/launchd.plist"
	before := sessionPlist(t, root, cache+".orig")["LaunchDaemons"].(map[string]any)
	after := sessionPlist(t, root, cache)["LaunchDaemons"].(map[string]any)
	if !intactAccountJobs(after, before, true) {
		t.Error("the installed account and store table would be rewritten on refresh")
	}
	guest, err := os.OpenRoot(root)
	if err != nil {
		t.Fatal(err)
	}
	defer guest.Close()
	overrides := sessionPlist(t, root, "private/var/db/com.apple.xpc.launchd/disabled.plist")
	expected := map[string]bool{}
	for _, group := range [][]string{accountServiceLabels, iosAccountClients, storeDownloadClients, storeDownloadServices,
		{"com.apple.accountsd", "com.apple.amsaccountsd"}} {
		for _, label := range group {
			expected[label] = true
		}
	}
	seen := map[string]bool{}
	for key, value := range before {
		source, _ := value.(map[string]any)
		label, _ := source["Label"].(string)
		// Registration and executable availability are separate checks.
		// A guest-absolute symlink cannot be followed by os.Root, so a
		// failed host stat is inconclusive. Never follow it outside root.
		compared := label == "com.apple.fairplayd.H2"
		if compared || slices.Contains(storeDownloadClients, label) ||
			slices.Contains(storeDownloadServices, label) || label == "com.apple.akd" ||
			label == "com.apple.amsaccountsd" {
			path := jobProgram(source)
			info, err := guest.Stat(strings.TrimPrefix(path, "/"))
			present := filepath.IsAbs(path) && err == nil && info.Mode().IsRegular() && info.Size() > 0
			t.Logf("firmware program %s confirmed: %t", label, present)
			if compared {
				t.Logf("on-demand comparison removes startup events: %t",
					source["RunAtLoad"] != nil || source["KeepAlive"] != nil || source["LaunchEvents"] != nil)
			}
		}
		if !expected[label] && !strings.HasSuffix(jobProgram(source), "/AuthenticationServicesAgent") {
			continue
		}
		seen[label] = true
		job, _ := after[key].(map[string]any)
		if overrides[label] == true {
			t.Errorf("%s disabled", label)
		}
		for _, attr := range []string{"Label", "Program", "ProgramArguments", "UserName", "GroupName",
			"Disabled", "_LimitLoadToDeviceTree", "_LimitLoadFromDeviceTree", "LimitLoadToSessionType",
			"EnvironmentVariables", "Sockets", "MachServices"} {
			if !reflect.DeepEqual(job[attr], source[attr]) {
				t.Errorf("%s changed %s", label, attr)
			}
		}
		if slices.Contains(storeDownloadClients, label) {
			events, _ := job["LaunchEvents"].(map[string]any)
			want := storeLaunchEvents(source)
			if !reflect.DeepEqual(events, want) {
				t.Errorf("%s background session registrations differ", label)
			}
			t.Logf("%s declares background transfer events: %t", label, want != nil)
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
	for _, label := range append(slices.Clone(storeDownloadClients), storeDownloadServices...) {
		t.Logf("native download dependency %s present: %t", label, seen[label])
	}
	for _, label := range iosAccountClients {
		if !seen[label] {
			t.Logf("%s is absent from this image", label)
		}
	}
}
