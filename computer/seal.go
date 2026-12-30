package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
)

// The key both sides hold. Everything is AES-256-GCM: 12 bytes nonce, the sealed text, 16 bytes tag. The text is one line of JSON, then raw bytes.
type key []byte

type message map[string]any

func hash(parts ...[]byte) []byte { h := sha256.New(); for _, p := range parts { h.Write(p) }; return h.Sum(nil) }
func (k key) room() string        { return hex.EncodeToString(hash([]byte("room"), k)) }
func random(n int) []byte         { b := make([]byte, n); rand.Read(b); return b }

func gcm(k []byte) cipher.AEAD { b, _ := aes.NewCipher(k); g, _ := cipher.NewGCM(b); return g }

func (k key) seal(m message, body []byte) []byte {
	head, _ := json.Marshal(m)
	nonce := random(12)
	return gcm(hash([]byte("seal"), k)).Seal(nonce, nonce, append(append(head, '\n'), body...), []byte("to phone"))
}

func (k key) open(b []byte) (message, []byte, error) { return unseal(hash([]byte("seal"), k), b) }

func unseal(k, b []byte) (message, []byte, error) {
	if len(b) < 29 { return nil, nil, errors.New("too short") }
	t, err := gcm(k).Open(nil, b[:12], b[12:], []byte("to computer"))
	if err != nil { return nil, nil, err }
	head, body, _ := bytes.Cut(t, []byte("\n"))
	var m message
	err = json.Unmarshal(head, &m)
	return m, body, err
}

func (m message) str(k string) string { s, _ := m[k].(string); return s }
func (m message) num(k string) int64  { n, _ := m[k].(float64); return int64(n) }
