package main

import (
	"bufio"
	"encoding/base64"
	"encoding/json"
	"os"
	"sync"
	"time"
)

// For AI apps that take MCP servers and have no terminal. Both the old way (initialize) and the one of 2026-07-28 (nothing to begin with).
const patience = 50 * time.Second // some apps give up after a minute

type object = map[string]any

func text(s string) object { return object{"description": s, "type": "string"} }

var tools = []object{
	{"name": "hand", "description": "Give a job to hand, the assistant on the user's phone. It uses any app there by itself. Say everything in plain words, with names, messages and captions word for word: it cannot see this conversation. Files are put on the phone first. Returns what came of it. Only for what the user asked for: posts and messages go out as them.",
		"inputSchema": object{"type": "object", "required": []string{"job"}, "properties": object{"job": text("The whole job."), "files": object{"type": "array", "items": object{"type": "string"}, "description": "Full paths on this computer."}}}},
	{"name": "hand_more", "description": "wait: go on waiting for the last job. screen: see the phone's screen. stop: stop the job. get: copy a file from the phone to this computer.",
		"inputSchema": object{"type": "object", "required": []string{"do"}, "properties": object{"do": object{"type": "string", "enum": []string{"wait", "screen", "stop", "get"}}, "path": text("For get: full path on the phone."), "to": text("For get: where to put it here.")}}},
}

func serve(p *phone) {
	var out sync.Mutex
	in := bufio.NewReaderSize(os.Stdin, 1<<20)
	say := func(o object) { out.Lock(); defer out.Unlock(); o["jsonrpc"] = "2.0"; json.NewEncoder(os.Stdout).Encode(o) }
	me := object{"name": "hand", "version": version}
	var last chan outcome // the job under way
	var now string; var mu sync.Mutex
	var rest *time.Timer
	wait := func(c chan outcome) ([]object, bool) {
		select {
		case o := <-c:
			c <- o // for whoever asks again
			if o.err != nil { return []object{{"type": "text", "text": o.err.Error()}}, true }
			return []object{{"type": "text", "text": o.text}}, false
		case <-time.After(patience):
			mu.Lock(); defer mu.Unlock()
			return []object{{"type": "text", "text": "Still " + now + ". Call hand_more with do=wait."}}, false
		}
	}
	call := func(name string, a struct { Job, Do, Path, To string; Files []string }) ([]object, bool) {
		bad := func(err error) ([]object, bool) { return []object{{"type": "text", "text": err.Error()}}, true }
		if p == nil { var err error; if p, err = open(); err != nil { p = nil; return bad(err) } }
		if name == "hand" { a.Do = "job" }
		switch a.Do {
		case "job":
			c := make(chan outcome, 1); last = c; now = "working"
			note := func(s string) { mu.Lock(); now = s; mu.Unlock() }
			p.note, p.wake = note, 3*time.Minute
			go func() { id, r, err := p.start(a.Job, a.Files, note); if err != nil { c <- outcome{err: err}; return }; c <- p.follow(id, r, time.Now().Add(6*time.Hour), note) }()
			return wait(c)
		case "wait":
			if last == nil { c := make(chan outcome, 1); last = c; now = "working"; go func() { c <- p.follow(p.l.Job, nil, time.Now().Add(6*time.Hour), func(string) {}) }() }
			return wait(last)
		case "stop": if _, err := p.one(message{"op": "stop"}, nil, 20*time.Second); err != nil { return bad(err) }; return []object{{"type": "text", "text": "Stopped."}}, false
		case "get": to, err := p.get(a.Path, a.To); if err != nil { return bad(err) }; return []object{{"type": "text", "text": "Saved at " + to}}, false
		case "screen":
			r, err := p.one(message{"op": "see"}, nil, 30*time.Second); if err != nil { return bad(err) }
			o := []object{{"type": "text", "text": r.m.str("text")}}
			if len(r.body) > 0 { o = append(o, object{"type": "image", "mimeType": "image/jpeg", "data": base64.StdEncoding.EncodeToString(r.body)}) }
			return o, false
		}
		return []object{{"type": "text", "text": "do is wait, screen, stop or get"}}, true
	}
	var one sync.Mutex
	for {
		l, err := in.ReadBytes('\n')
		if len(l) > 1 {
			var q struct { ID any; Method string; Params json.RawMessage }
			if json.Unmarshal(l, &q) == nil && q.ID != nil {
				ok := func(r object) { r["resultType"] = "complete"; say(object{"id": q.ID, "result": r}) }
				switch q.Method {
				case "initialize":
					var v struct { ProtocolVersion string }
					json.Unmarshal(q.Params, &v)
					ok(object{"protocolVersion": v.ProtocolVersion, "capabilities": object{"tools": object{}}, "serverInfo": me})
				case "server/discover": ok(object{"supportedVersions": []string{"2026-07-28", "2025-11-25", "2025-06-18"}, "capabilities": object{"tools": object{}}, "ttlMs": 3600000, "cacheScope": "public", "_meta": object{"io.modelcontextprotocol/serverInfo": me}})
				case "ping": ok(object{})
				case "tools/list": ok(object{"tools": tools, "ttlMs": 3600000, "cacheScope": "public"})
				case "tools/call":
					var c struct { Name string; Arguments struct { Job, Do, Path, To string; Files []string } }
					json.Unmarshal(q.Params, &c)
					go func() {
						one.Lock(); defer one.Unlock()
						if rest != nil { rest.Stop() }
						o, bad := call(c.Name, c.Arguments)
						ok(object{"content": o, "isError": bad})
						if p != nil { rest = time.AfterFunc(time.Minute, func() { one.Lock(); defer one.Unlock(); if last == nil || len(last) > 0 { p.close() } }) } // the phone may sleep again
					}()
				default: say(object{"id": q.ID, "error": object{"code": -32601, "message": "not known here"}})
				}
			}
		}
		if err != nil { return }
	}
}
