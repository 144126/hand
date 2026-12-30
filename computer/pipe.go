package main

import (
	"bufio"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

// A line to the phone, whichever way it goes: over the wifi straight to it, or through the relay.
type pipe interface {
	send([]byte) error
	next() (data []byte, word string, err error) // word: something the relay itself says
	close()
}

const biggest = 1 << 20

// ---- straight to the phone: four bytes of length, then the sealed message ----

type direct struct { c net.Conn; r *bufio.Reader; mu sync.Mutex }

func dialPhone(addr string, wait time.Duration) (pipe, error) {
	c, err := net.DialTimeout("tcp", addr, wait)
	if err != nil { return nil, err }
	return &direct{c: c, r: bufio.NewReaderSize(c, 64<<10)}, nil
}
func (d *direct) send(b []byte) error {
	d.mu.Lock(); defer d.mu.Unlock()
	d.c.SetWriteDeadline(time.Now().Add(20 * time.Second))
	_, err := (&net.Buffers{binary.BigEndian.AppendUint32(nil, uint32(len(b))), b}).WriteTo(d.c)
	return err
}
func (d *direct) next() ([]byte, string, error) {
	var n uint32
	if err := binary.Read(d.r, binary.BigEndian, &n); err != nil { return nil, "", err }
	if n > biggest { return nil, "", errors.New("that is not hand") }
	b := make([]byte, n)
	_, err := io.ReadFull(d.r, b)
	return b, "", err
}
func (d *direct) close() { d.c.Close() }

// ---- through the relay: a WebSocket, just the parts of it we need ----

type socket struct { c net.Conn; r *bufio.Reader; mu sync.Mutex; over chan struct{}; once sync.Once }

func relay() string { if r := os.Getenv("HAND_RELAY"); r != "" { return r }; return "wss://hand.red9.me" }

func dialRelay(room, as string) (pipe, error) {
	u, err := url.Parse(relay() + "/" + room + "?as=" + as)
	if err != nil { return nil, err }
	host := u.Host
	d := &net.Dialer{Timeout: 10 * time.Second}
	var c net.Conn
	if u.Scheme == "ws" { c, err = d.Dial("tcp", host) } else {
		if u.Port() == "" { host += ":443" }
		c, err = tls.DialWithDialer(d, "tcp", host, &tls.Config{NextProtos: []string{"http/1.1"}})
	}
	if err != nil { return nil, errors.New("no connection to the relay. Is this computer online?") }
	c.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Fprintf(c, "GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: %s\r\nUser-Agent: hand\r\n\r\n", u.RequestURI(), u.Host, base64.StdEncoding.EncodeToString(random(16)))
	s := &socket{c: c, r: bufio.NewReaderSize(c, 64<<10), over: make(chan struct{})}
	res, err := http.ReadResponse(s.r, nil)
	if err != nil { c.Close(); return nil, err }
	if res.StatusCode != 101 { c.Close(); return nil, fmt.Errorf("the relay said %s", res.Status) }
	c.SetDeadline(time.Time{})
	go func() { // a silent line is cut after a minute
		t := time.NewTicker(40 * time.Second); defer t.Stop()
		for { select { case <-t.C: if s.frame(9, nil) != nil { return }; case <-s.over: return } }
	}()
	return s, nil
}

func (s *socket) frame(kind byte, b []byte) error {
	h := []byte{0x80 | kind}
	switch n := len(b); {
	case n < 126: h = append(h, 0x80|byte(n))
	case n < 1<<16: h = binary.BigEndian.AppendUint16(append(h, 0x80|126), uint16(n))
	default: h = binary.BigEndian.AppendUint64(append(h, 0x80|127), uint64(n))
	}
	// the mask is there so that old proxies do not take our bytes for a web page. they are sealed and random already, so zeros will do
	h = append(h, 0, 0, 0, 0)
	s.mu.Lock(); defer s.mu.Unlock()
	s.c.SetWriteDeadline(time.Now().Add(60 * time.Second))
	_, err := (&net.Buffers{h, b}).WriteTo(s.c)
	return err
}
func (s *socket) send(b []byte) error { return s.frame(2, b) }
func (s *socket) next() ([]byte, string, error) {
	var all []byte; var kind byte
	for {
		h := make([]byte, 2)
		if _, err := io.ReadFull(s.r, h); err != nil { return nil, "", err }
		n := uint64(h[1] & 127)
		if n == 126 { var x uint16; if err := binary.Read(s.r, binary.BigEndian, &x); err != nil { return nil, "", err }; n = uint64(x) } else if n == 127 { if err := binary.Read(s.r, binary.BigEndian, &n); err != nil { return nil, "", err } }
		if n+uint64(len(all)) > biggest { return nil, "", errors.New("too big") }
		b := make([]byte, n)
		if _, err := io.ReadFull(s.r, b); err != nil { return nil, "", err }
		switch op := h[0] & 15; op {
		case 8: return nil, "", io.EOF
		case 9: s.frame(10, b)
		case 10:
		default:
			if op != 0 { kind = op }
			all = append(all, b...)
			if h[0]&0x80 == 0 { continue }
			if kind == 1 { return nil, strings.TrimSpace(string(all)), nil }
			return all, "", nil
		}
	}
}
func (s *socket) close() { s.once.Do(func() { close(s.over); s.frame(8, nil); s.c.Close() }) }
