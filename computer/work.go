package main

import (
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const piece = 512 << 10

// Four pieces are under way at a time, so a long line stays full.
func each(size int64, f func(at int64, n int) error) error {
	at := make(chan int64); bad := make(chan error, 4); stop := make(chan struct{})
	var w sync.WaitGroup; var once sync.Once
	for i := 0; i < 4; i++ { w.Add(1); go func() { defer w.Done(); for a := range at { if err := f(a, int(min(piece, size-a))); err != nil { once.Do(func() { bad <- err; close(stop) }); return } } }() }
	func() { defer close(at); for a := int64(0); a < size; a += piece { select { case at <- a: case <-stop: return } } }()
	w.Wait()
	select { case err := <-bad: return err; default: return nil }
}

func (p *phone) put(path string, say func(string)) (string, error) {
	f, err := os.Open(path)
	if err != nil { return "", err }
	defer f.Close()
	s, err := f.Stat()
	if err != nil { return "", err }
	if !s.Mode().IsRegular() || s.Size() == 0 { return "", fmt.Errorf("%s is empty or not a file", path) }
	id, name := hex.EncodeToString(random(16)), filepath.Base(path)
	err = each(s.Size(), func(at int64, n int) error {
		b := make([]byte, n)
		if _, err := f.ReadAt(b, at); err != nil { return err }
		say(fmt.Sprintf("sending %s, %d%%", name, at*100/s.Size()))
		_, err := p.one(message{"op": "piece", "file": id, "at": at}, b, 90*time.Second)
		return err
	})
	if err != nil { return "", err }
	r, err := p.one(message{"op": "file", "file": id, "name": name, "size": s.Size()}, nil, 60*time.Second)
	return r.m.str("path"), err
}

func (p *phone) get(from, to string) (string, error) {
	if to == "" { to = filepath.Base(from) } else if s, err := os.Stat(to); err == nil && s.IsDir() { to = filepath.Join(to, filepath.Base(from)) }
	to, _ = filepath.Abs(to)
	if _, err := os.Stat(to); err == nil { return "", fmt.Errorf("there is already a file at %s", to) }
	r, err := p.one(message{"op": "get", "path": from, "at": 0}, nil, 30*time.Second)
	if err != nil { return "", err }
	size := r.m.num("size")
	f, err := os.CreateTemp(filepath.Dir(to), ".hand-*")
	if err != nil { return "", err }
	defer os.Remove(f.Name())
	defer f.Close()
	if _, err = f.Write(r.body); err != nil { return "", err }
	err = each(size, func(at int64, n int) error {
		if at < int64(len(r.body)) { return nil }
		b, err := p.one(message{"op": "get", "path": from, "at": at}, nil, 60*time.Second)
		if err != nil { return err }
		if len(b.body) != n { return errors.New("the file changed while it was copied") }
		_, err = f.WriteAt(b.body, at)
		return err
	})
	if err != nil { return "", err }
	f.Close()
	return to, os.Rename(f.Name(), to)
}

// What came of a job. over is false while hand still works on it, or waits for something.
type outcome struct { text string; over bool; err error }

func (p *phone) start(job string, files []string, say func(string)) (string, chan reply, error) {
	r, err := p.one(message{"op": "hi"}, nil, 30*time.Second)
	if err != nil { return "", nil, err }
	if b := r.m.str("busy"); b != "" { return "", nil, errors.New("hand is busy: " + b + ". Try again when that is over") }
	if r.m["far"] == false && adb() != "" { background() } // without it the job would be done on the screen they are using
	paths := []string{}
	for _, f := range files { at, err := p.put(f, say); if err != nil { return "", nil, err }; paths = append(paths, at) }
	id := hex.EncodeToString(random(4))
	_, c, err := p.ask(message{"op": "job", "job": id, "text": job, "files": paths}, nil, 30*time.Second)
	if err != nil { return "", nil, err }
	p.mu.Lock(); p.l.Job = id; p.l.save(); p.mu.Unlock()
	return id, c, nil
}

// The phone says by itself when something changes. We only ask again when the line broke.
func (p *phone) follow(id string, c chan reply, until time.Time, say func(string)) outcome {
	now := "working"
	for {
		if c == nil {
			var err error
			if _, c, err = p.ask(message{"op": "wait", "job": id}, nil, max(10*time.Second, time.Until(until))); err != nil { return outcome{err: err, over: true} }
		}
		select {
		case r := <-c:
			t := r.m.str("text")
			switch r.m.str("state") {
			case "": continue
			case "done": return outcome{text: t, over: true}
			case "failed", "stopped": return outcome{err: errors.New(r.m.str("state") + ": " + t), over: true}
			case "asks": now = "waiting for the user, who has to answer on the phone: " + t; say(now)
			case "waits": now = "waiting for something slow on the phone: " + t; say(now)
			default: now = "working"
			}
		case <-time.After(time.Second):
			p.mu.Lock(); gone := p.line == nil; p.mu.Unlock()
			if gone { c = nil }
			if time.Now().After(until) { return outcome{text: now} }
		}
	}
}
