// Loaded into Claude Code first, only on Intel-type devices (the emulator, Chromebooks). Android blocks the old Linux
// calls there (mkdir, rename...), so this does each one through its newer twin. ARM phones never had the old ones.
// build: clang --target=x86_64-linux-android33 -shared -nostdlib -fPIC -O2 -fno-stack-protector -o ../app/src/main/jniLibs/x86_64/libshim.so shim.c
typedef long l;
static l call(l n, l a, l b, l c, l d, l e) {
	l r; register l r10 asm("r10") = d; register l r8 asm("r8") = e; register l r9 asm("r9") = 0;
	asm volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9) : "rcx", "r11", "memory");
	return r;
}
enum { HERE = -100, SIGSYS = 31 };
static l twin(l n, l a, l b, l c, l d) {
	switch (n) {
	case 2: return call(257, HERE, a, b, c, 0); // open
	case 4: return call(262, HERE, a, b, 0, 0); // stat
	case 6: return call(262, HERE, a, b, 0x100, 0); // lstat
	case 7: { l t[2] = { (int)c / 1000, (int)c % 1000 * 1000000L }; return call(271, a, b, (int)c < 0 ? 0 : (l)t, 0, 8); } // poll
	case 21: return call(269, HERE, a, b, 0, 0); // access
	case 22: return call(293, a, 0, 0, 0, 0); // pipe
	case 33: return a == b ? call(72, a, 1, 0, 0, 0) < 0 ? -9 : b : call(292, a, b, 0, 0, 0); // dup2
	case 76: return -38;
	case 82: return call(264, HERE, a, HERE, b, 0); // rename
	case 83: return call(258, HERE, a, b, 0, 0); // mkdir
	case 84: return call(263, HERE, a, 0x200, 0, 0); // rmdir
	case 85: return call(257, HERE, a, 0x241, b, 0); // creat
	case 86: return call(265, HERE, a, HERE, b, 0); // link
	case 87: return call(263, HERE, a, 0, 0, 0); // unlink
	case 88: return call(266, a, HERE, b, 0, 0); // symlink
	case 89: return call(267, HERE, a, b, c, 0); // readlink
	case 90: return call(268, HERE, a, b, 0, 0); // chmod
	case 92: return call(260, HERE, a, b, c, 0); // chown
	case 111: return call(121, 0, 0, 0, 0, 0); // getpgrp
	case 213: return call(291, 0, 0, 0, 0, 0); // epoll_create
	case 232: return call(281, a, b, c, d, 0); // epoll_wait
	case 253: return call(294, 0, 0, 0, 0, 0); // inotify_init
	case 284: return call(290, a, 0, 0, 0, 0); // eventfd
	}
	return -38; // not here
}
static void missing(int sig, void *info, void *ctx) {
	l *r = (l *)((char *)ctx + 40); // r8..r15 rdi rsi rbp rbx rdx rax
	r[13] = twin(((int *)info)[6], r[8], r[9], r[12], r[2]);
}
struct act { void (*f)(int, void *, void *); l flags; void (*back)(void); l mask; };
__attribute__((naked)) static void back(void) { asm("mov $15, %eax; syscall"); }
extern void *dlsym(void *, const char *);
int sigaction(int sig, const void *a, void *old) { // Claude's own catcher would only say "not here"
	static int (*real)(int, const void *, void *);
	if (sig == SIGSYS) return 0;
	if (!real) real = dlsym((void *)-1, "sigaction");
	return real(sig, a, old);
}
__attribute__((constructor)) static void start(void) {
	struct act a = { missing, 0x54000004, back, 0 }; // nested, restart, with a way back, with info
	call(13, SIGSYS, (l)&a, 0, 8, 0);
}
