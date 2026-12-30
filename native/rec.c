// Claude Code asks for sound by starting a program called rec. This is that program: it passes on what hand hears.
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
int main(int n, char **a) {
	for (int i = 1; i < n; i++) if (!strcmp(a[i], "--version")) return write(1, "rec: SoX v14.4.2\n", 17) != 17;
	const char *p = getenv("HAND_MIC"); int f = p ? open(p, O_RDONLY) : -1; char b[4096]; ssize_t k;
	if (f < 0) return 1;
	while ((k = read(f, b, sizeof b)) > 0) for (ssize_t i = 0, w; i < k; i += w) if ((w = write(1, b + i, k - i)) <= 0) return 0;
	return 0;
}
