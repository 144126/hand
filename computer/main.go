// hand gives jobs and files to hand, the assistant on your phone, from any computer and any AI agent.
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const version = "1"

const help = `hand gives jobs to hand, the assistant on your phone.

  hand "what to do" [file...]   do a job there, wait, and print what came of it
  hand wait                     go on waiting for the last job
  hand stop                     stop what it is doing
  hand screen [picture.jpg]     what is on the phone's screen right now
  hand put <file>...            copy files to the phone
  hand get <path> [to]          copy a file from the phone
  hand background               let it work on a hidden screen, so nobody is disturbed. needs adb, once after
                                the phone was started. a job does this by itself when adb is there
  hand link <code>              link this computer. the code comes from hand's settings on the phone.
                                several can be linked; the one in use answers
  hand unlink                   forget every phone
  hand mcp                      an MCP server, for AI apps without a terminal

A job waits for 110 seconds and goes on by itself after that. HAND_WAIT=600 waits longer.`

func main() {
	a := os.Args[1:]
	if len(a) == 0 || a[0] == "help" || a[0] == "-h" || a[0] == "--help" { fmt.Println(help); return }
	if err := run(a[0], a[1:]); err != nil { fmt.Fprintln(os.Stderr, "hand:", err); os.Exit(1) }
}

func run(do string, a []string) error {
	switch do {
	case "version", "--version": fmt.Println(version); return nil
	case "link":
		if len(a) == 0 { return fmt.Errorf("hand link CODE. the code comes from hand's settings on the phone") }
		l, err := pair(strings.Join(a, ""))
		if err != nil { return err }
		fmt.Println("Linked with", l.Phone+".")
		teach()
		return nil
	case "unlink":
		unteach()
		for _, l := range links() { if err := os.Remove(l.file); err != nil { return err } }
		fmt.Println("Forgotten here. To shut out every linked computer, tap unlink on the phone.")
		return nil
	case "mcp": serve(nil); return nil
	case "background":
		if err := background(); err != nil { return err }
		fmt.Println("hand works on its own hidden screen now.")
		return nil
	}
	p, err := open()
	if err != nil { return err }
	defer p.close()
	say := func(string) {}
	if s, err := os.Stderr.Stat(); err == nil && s.Mode()&os.ModeCharDevice != 0 { say = func(t string) { fmt.Fprintf(os.Stderr, "\r\033[K%s", t) }; defer fmt.Fprint(os.Stderr, "\r\033[K") }
	secs := 110 // most agents give a command two minutes
	if n, err := strconv.Atoi(os.Getenv("HAND_WAIT")); err == nil && n > 0 { secs = n }
	until := time.Now().Add(time.Duration(secs) * time.Second)
	p.note, p.wake = say, time.Duration(max(secs-10, 20))*time.Second
	show := func(o outcome) error {
		say("")
		if o.err != nil { return o.err }
		if !o.over { fmt.Printf("Still %s. Run: hand wait\n", o.text); return nil }
		fmt.Println(o.text)
		return nil
	}
	switch do {
	case "wait":
		if p.l.Job == "" { return fmt.Errorf("there was no job yet") }
		return show(p.follow(p.l.Job, nil, until, say))
	case "stop":
		if _, err := p.one(message{"op": "stop"}, nil, 20*time.Second); err != nil { return err }
		fmt.Println("Stopped.")
	case "screen":
		r, err := p.one(message{"op": "see"}, nil, 30*time.Second)
		if err != nil { return err }
		fmt.Println(r.m.str("text"))
		if len(r.body) > 0 {
			f := filepath.Join(os.TempDir(), "hand-screen.jpg")
			if len(a) > 0 { f = a[0] }
			if err := os.WriteFile(f, r.body, 0o600); err != nil { return err }
			fmt.Println("picture:", f)
		}
	case "put":
		if len(a) == 0 { return fmt.Errorf("hand put <file>...") }
		for _, f := range a { at, err := p.put(f, say); say(""); if err != nil { return err }; fmt.Println(at) }
	case "get":
		if len(a) == 0 { return fmt.Errorf("hand get <path on the phone> [to]") }
		to := ""
		if len(a) > 1 { to = a[1] }
		at, err := p.get(a[0], to)
		if err != nil { return err }
		fmt.Println(at)
	default:
		if do == "do" && len(a) > 0 { do, a = a[0], a[1:] } else if !strings.Contains(strings.TrimSpace(do), " ") { return fmt.Errorf("there is no command %q. A job goes in quotes: hand \"post this\" picture.jpg", do) }
		for _, f := range a { if _, err := os.Stat(f); err != nil { return fmt.Errorf("no file at %s. put the whole job in quotes, and only files after it", f) } }
		id, c, err := p.start(do, a, say)
		if err != nil { say(""); return err }
		return show(p.follow(id, c, until, say))
	}
	return nil
}
