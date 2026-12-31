package main

import (
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// What `hand link` leaves on this computer. Whoever has the key can use the phone, so only the owner may read the file.
type link struct {
	Key   string   `json:"key"`
	Phone string   `json:"phone"`
	Lan   []string `json:"lan,omitempty"` // where the phone was last seen on a wifi
	Job   string   `json:"job,omitempty"` // the last one, for `hand wait`
	file  string
}

func linkFile() string {
	if f := os.Getenv("HAND_LINK"); f != "" { return f }
	d, _ := os.UserConfigDir()
	return filepath.Join(d, "hand", "link.json")
}
func (l *link) save() error {
	b, _ := json.Marshal(l)
	f := l.file
	os.MkdirAll(filepath.Dir(f), 0o700)
	t := fmt.Sprintf("%s.%d", f, os.Getpid())
	if err := os.WriteFile(t, append(b, '\n'), 0o600); err != nil { return err }
	return os.Rename(t, f)
}
// More than one hand can be linked: another phone, or another user of the same one. The newest is in link.json, the others beside it.
func links() []*link {
	f := linkFile(); all := []string{f}
	if os.Getenv("HAND_LINK") == "" { more, _ := filepath.Glob(filepath.Join(filepath.Dir(f), "link-*.json")); all = append(all, more...) }
	var out []*link
	for _, f := range all { l := &link{file: f}; if b, err := os.ReadFile(f); err == nil && json.Unmarshal(b, l) == nil { out = append(out, l) } }
	return out
}

type reply struct { m message; body []byte }

type phone struct {
	l       *link
	k       key
	mu      sync.Mutex
	line    pipe
	waiting map[string]chan reply
	why     string        // the relay's word for why nobody answers
	here    chan struct{} // closed when the phone is on the line
	heard   time.Time     // the last sign of life on this line
	again   bool          // the relay says the phone is there, but it does not answer: call it anyway
	wake    time.Duration // how long it may take to wake up
	note    func(string)
}

// Only the hand of the user who is on the phone right now answers. So with several, whoever does is it.
func open() (*phone, error) {
	var all []*phone
	for _, l := range links() {
		k, err := base64.RawURLEncoding.DecodeString(l.Key)
		if err != nil { return nil, err }
		all = append(all, &phone{l: l, k: k, waiting: map[string]chan reply{}, wake: 100 * time.Second, note: func(string) {}})
	}
	if len(all) == 0 { return nil, errors.New("this computer is not linked to a phone yet. On the phone open hand, settings, \"your computer\", link a computer. Then run here: hand link CODE") }
	if len(all) == 1 { return all[0], nil }
	type said struct { p *phone; err error }
	c := make(chan said, len(all))
	for _, p := range all { go func(p *phone) { _, err := p.one(message{"op": "hi"}, nil, 100*time.Second); c <- said{p, err} }(p) }
	var err error
	for range all {
		x := <-c
		if x.err != nil { if err == nil { err = x.err }; continue }
		for _, p := range all { if p != x.p { go p.close() } }
		return x.p, nil
	}
	return nil, err
}

// The wifi gets a head start, because over it nobody has to be woken and nothing uses up mobile data. Whoever is first is it.
func (p *phone) dial() (pipe, chan struct{}, error) {
	p.mu.Lock(); defer p.mu.Unlock()
	if p.line != nil { return p.line, p.here, nil }
	type got struct { p pipe; err error; near bool }
	c := make(chan got, len(p.l.Lan)+1)
	for _, a := range p.l.Lan { go func(a string) { x, err := dialPhone(a, 1200*time.Millisecond); if err == nil && !p.known(x) { x.close(); err = errors.New("someone else") }; c <- got{x, err, true} }(a) }
	left, far := len(p.l.Lan), false
	as := "computer"; if p.again { as += "&again=1"; p.again = false }
	start := func() { if !far { far = true; left++; go func() { x, err := dialRelay(p.k.room(), as); c <- got{x, err, false} }() } }
	if left == 0 { start() }
	head := time.After(200 * time.Millisecond)
	var err error
	for left > 0 {
		select {
		case <-head: start()
		case g := <-c:
			left--
			if g.err != nil { if !g.near || err == nil { err = g.err }; if left == 0 { start() }; continue }
			n := left
			go func() { for ; n > 0; n-- { if o := <-c; o.err == nil { o.p.close() } } }()
			p.line, p.here, p.why, p.heard = g.p, make(chan struct{}), "", time.Now()
			if g.near { close(p.here) }
			go p.read(g.p, p.here, g.near)
			return p.line, p.here, nil
		}
		if far && left == 0 { break }
	}
	return nil, nil, err
}

// Another device may have the address now. Only our phone can answer this.
func (p *phone) known(x pipe) bool {
	ok := make(chan bool, 1)
	go func() {
		id := hex.EncodeToString(random(8))
		if x.send(p.k.seal(message{"op": "hi", "id": id, "t": time.Now().UnixMilli()}, nil)) != nil { ok <- false; return }
		b, _, err := x.next()
		if err != nil { ok <- false; return }
		m, _, err := p.k.open(b)
		ok <- err == nil && m.str("id") == id
	}()
	select { case r := <-ok: return r; case <-time.After(1200 * time.Millisecond): return false }
}

func (p *phone) read(x pipe, here chan struct{}, isHere bool) {
	for {
		b, word, err := x.next()
		if err != nil { break }
		p.mu.Lock()
		p.heard = time.Now()
		if word != "" {
			if word == "here" { if !isHere { isHere = true; close(here) } } else { p.why = word }
		} else if m, body, err := p.k.open(b); err == nil {
			if !isHere { isHere = true; close(here) }
			if c := p.waiting[m.str("id")]; c != nil { select { case c <- reply{m, body}: default: } }
			if lan, ok := m["lan"].([]any); ok { p.met(lan) }
		}
		p.mu.Unlock()
	}
	x.close()
	p.mu.Lock(); if p.line == x { p.line = nil }; p.mu.Unlock()
}

func (p *phone) met(lan []any) {
	var a []string
	for _, x := range lan { if s, ok := x.(string); ok && len(a) < 4 { a = append(a, s) } }
	if strings.Join(a, " ") != strings.Join(p.l.Lan, " ") { p.l.Lan = a; p.l.save() }
}

func (p *phone) close() { p.mu.Lock(); defer p.mu.Unlock(); if p.line != nil { p.line.close(); p.line = nil } }

// Sent again until it is answered: the phone does the same id only once. The channel keeps getting what comes later under the same id.
func (p *phone) ask(m message, body []byte, wait time.Duration) (reply, chan reply, error) {
	id := hex.EncodeToString(random(8)); m["id"] = id
	c := make(chan reply, 32)
	p.mu.Lock(); p.waiting[id] = c; p.mu.Unlock()
	begin := time.Now(); end := begin.Add(wait)
	var err error
	for pause := 2 * time.Second; time.Now().Before(end); pause = min(pause*2, 8*time.Second) {
		var x pipe; var here chan struct{}
		if x, here, err = p.dial(); err != nil { time.Sleep(time.Second); continue }
		if !p.awake(x, here, begin, &end) { p.drop(x); continue }
		m["t"] = time.Now().UnixMilli()
		if x.send(p.k.seal(m, body)) != nil { p.drop(x); continue }
		select {
		case r := <-c:
			if e := r.m.str("error"); e != "" { p.forget(id); return r, nil, errors.New(e) }
			return r, c, nil
		case <-time.After(pause + time.Duration(len(body))*10*time.Microsecond):
			p.mu.Lock(); dead := time.Since(p.heard) > 6*time.Second+time.Duration(len(body))*80*time.Microsecond; p.again = p.again || dead; p.mu.Unlock()
			if dead { p.drop(x) }
		}
	}
	p.forget(id)
	if err == nil { p.mu.Lock(); w := p.why; p.mu.Unlock()
		switch { case w == "waking": err = errors.New("the phone was called and has not woken up yet. It is off or offline, or its wifi holds Google's call back, which can take three minutes. Try again in a moment")
		case strings.HasPrefix(w, "asleep"): err = errors.New("the phone could not be woken (" + w + "). Open hand on it once, then try again")
		case w == "away": err = errors.New("the phone is not reachable. Open hand on it once, then try again")
		default: err = errors.New("the phone did not answer in time") } }
	return reply{}, nil, err
}
// Google's call reaches the phone within seconds. Only a wifi that cuts silent lines holds it back, up to three minutes, so one call is enough and we stay on the line.
func (p *phone) awake(x pipe, here chan struct{}, begin time.Time, end *time.Time) bool {
	for {
		select { case <-here: return true; case <-time.After(500 * time.Millisecond): }
		p.mu.Lock(); why, gone := p.why, p.line != x; p.mu.Unlock()
		if gone { return false }
		if why == "waking" {
			if e := begin.Add(p.wake); e.After(*end) { *end = e }
			if time.Since(begin) > 3*time.Second { p.note("waking the phone up") }
		}
		if time.Now().After(*end) { return false }
	}
}
func (p *phone) drop(x pipe) { x.close(); p.mu.Lock(); if p.line == x { p.line = nil }; p.mu.Unlock() }
func (p *phone) forget(id string) { p.mu.Lock(); delete(p.waiting, id); p.mu.Unlock() }
func (p *phone) one(m message, body []byte, wait time.Duration) (reply, error) {
	r, _, err := p.ask(m, body, wait)
	p.forget(r.m.str("id"))
	return r, err
}
