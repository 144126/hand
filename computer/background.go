package main

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// Starts the helper that gives hand a hidden screen. Only Android's shell may do that, and adb is the way to it.
// It runs on when the computer goes, until the phone is started again. See Far.kt.
const helper = `u=$(am get-current-user); a=$(pm path --user $u me.red9.hand | head -n 1 | cut -d: -f2); [ -n "$a" ] || exit 3
o=/data/local/tmp/hand-$u.log; CLASSPATH=$a setsid nohup app_process / me.red9.hand.FarShell $u >$o 2>&1 </dev/null &
for i in 1 2 3 4 5 6 7 8 9 10 11 12; do sleep 0.3; grep -q ready $o && exit 0; done; tail -n 3 $o; exit 4`

func adb() string {
	if a, err := exec.LookPath("adb"); err == nil { return a }
	home, _ := os.UserHomeDir()
	name := "adb"
	if runtime.GOOS == "windows" { name = "adb.exe" }
	for _, d := range []string{os.Getenv("ANDROID_HOME"), filepath.Join(home, "Android", "Sdk"), filepath.Join(home, "Library", "Android", "sdk"), filepath.Join(home, "AppData", "Local", "Android", "Sdk")} {
		if f := filepath.Join(d, "platform-tools", name); d != "" { if _, err := os.Stat(f); err == nil { return f } }
	}
	return ""
}

func background() error {
	a := adb()
	if a == "" { return errors.New("this needs adb, from Android's platform tools, and it is not on this computer") }
	ctx, end := context.WithTimeout(context.Background(), 15*time.Second)
	defer end()
	out, err := exec.CommandContext(ctx, a, "devices").Output()
	if err != nil { return err }
	last := errors.New("adb sees no phone. Turn on USB debugging or wireless debugging on it, and connect")
	for _, l := range strings.Split(string(out), "\n") {
		f := strings.Fields(l)
		if len(f) != 2 || f[1] != "device" { continue }
		b, err := exec.CommandContext(ctx, a, "-s", f[0], "shell", helper).CombinedOutput()
		if err == nil { return nil }
		last = errors.New("the helper did not start: " + strings.TrimSpace(string(b)))
	}
	return last
}
