package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// The code from the phone works once, for ten minutes. Both sides make a fresh key (X25519) and the code only proves who is who, so the
// relay learns nothing, and a code that is found later in some chat opens nothing.
func codeKey(code string) []byte {
	h := hash([]byte("hand"), []byte(code))
	for i := 0; i < 200_000; i++ { h = hash(h) } // makes guessing dear
	return h
}

func sign(k []byte, who string, parts ...[]byte) []byte {
	m := hmac.New(sha256.New, hash([]byte("mac"), k)); m.Write([]byte(who))
	for _, p := range parts { m.Write(p) }
	return m.Sum(nil)
}

func pair(code string) (*link, error) {
	code = strings.NewReplacer("-", "", " ", "", "O", "0", "I", "1", "L", "1").Replace(strings.ToUpper(code))
	if len(code) != 12 { return nil, errors.New("a code has 12 letters and digits, like K7QF-29XD-M4TB") }
	k := codeKey(code)
	x, err := dialRelay(hex.EncodeToString(hash([]byte("room"), k)), "computer")
	if err != nil { return nil, err }
	defer x.close()
	late := time.AfterFunc(25*time.Second, x.close); defer late.Stop()
	mine, _ := ecdh.X25519().GenerateKey(rand.Reader)
	pub := mine.PublicKey().Bytes()
	name, _ := os.Hostname()
	for {
		b, word, err := x.next()
		if err != nil { return nil, errors.New("the phone did not answer. Is the code still on its screen?") }
		if word == "away" { return nil, errors.New("this code is not open. On the phone, tap \"link a computer\" for a new one") }
		if word == "here" {
			if err := x.send(bytes.Join([][]byte{pub, sign(k, "computer", pub, []byte(name)), []byte(name)}, nil)); err != nil { return nil, err }
		}
		if len(b) < 64 { continue }
		theirs, err := ecdh.X25519().NewPublicKey(b[:32])
		if err != nil || !hmac.Equal(b[32:64], sign(k, "phone", b[:32], pub)) { return nil, errors.New("someone else answered. Make a new code") }
		s, err := mine.ECDH(theirs)
		if err != nil { return nil, err }
		m, _, err := unseal(hash([]byte("pair"), s, pub, b[:32]), b[64:])
		if err != nil { return nil, err }
		l := &link{Key: m.str("key"), Phone: m.str("phone")}
		if k, err := base64.RawURLEncoding.DecodeString(l.Key); err != nil || len(k) != 32 { return nil, errors.New("the phone sent no key") }
		l.file = linkFile()
		for _, o := range links() { // the ones before it stay
			if o.Key == l.Key { os.Remove(o.file) } else if o.file == l.file { o.file = filepath.Join(filepath.Dir(l.file), "link-"+hex.EncodeToString(random(4))+".json"); if err := o.save(); err != nil { return nil, err } }
		}
		return l, l.save()
	}
}

// ---- telling the agents on this computer about it ----

const skill = `---
name: hand
description: Do something on the user's phone. Use when they say "tell hand to ...", or want something posted, sent, called, looked up, opened or changed on their phone, or files moved to or from it.
---

hand is an assistant living on the user's phone. It uses any app there by itself. Give it whole jobs in plain words:

` + "```" + `sh
hand "post this on instagram with the caption: first light" ./sunrise.jpg
` + "```" + `

- The command waits and prints what came of it. If it says "still working", run ` + "`hand wait`" + `. Big files take time: allow a long timeout.
- hand cannot see this conversation or this computer. Put every name, message and caption in the job, word for word, and add files as extra arguments. They land in the phone's gallery or in Download/hand.
- Only do what the user asked for: posts and messages go out as them. Paying and deleting wait for their yes on the phone; you cannot give it.
- Other commands: ` + "`hand screen`" + ` (what is on the screen, with a picture), ` + "`hand get <path on the phone> [to]`" + `, ` + "`hand put <file>...`" + `, ` + "`hand stop`" + `.
- To get a file whose path you do not know, ask first: ` + "`hand \"what is the path of my newest screenshot\"`" + `.
`

func skillPlaces() []string {
	h, _ := os.UserHomeDir()
	a := []string{filepath.Join(h, ".agents", "skills")} // codex, gemini cli, cursor, opencode and most others
	c := os.Getenv("CLAUDE_CONFIG_DIR")
	if c == "" { c = filepath.Join(h, ".claude") }
	if _, err := os.Stat(c); err == nil { a = append(a, filepath.Join(c, "skills")) } // claude code looks only here
	return a
}
func teach() {
	for _, d := range skillPlaces() {
		f := filepath.Join(d, "hand", "SKILL.md")
		if err := os.MkdirAll(filepath.Dir(f), 0o755); err == nil { err = os.WriteFile(f, []byte(skill), 0o644); if err == nil { fmt.Println("Your AI agents can read how to use it in", f) } }
	}
}
func unteach() { for _, d := range skillPlaces() { if os.Remove(filepath.Join(d, "hand", "SKILL.md")) == nil { os.Remove(filepath.Join(d, "hand")) } } }
