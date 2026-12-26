// PATH entry for the APK's bundled JavaScript npm CLI.
#include <stdlib.h>
#include <stdio.h>
#include <unistd.h>

extern char **environ;

int main(int argc, char **argv) {
    const char *node = getenv("NODEHOST_NODE");
    const char *npm = getenv("NODEHOST_NPM");
    if (!node || !npm || *node != '/' || *npm != '/') {
        fputs("npm: NodeHost terminal environment unavailable\n", stderr);
        return 126;
    }
    char **command = calloc((size_t)argc + 2, sizeof(*command));
    if (!command) return 126;
    command[0] = (char *)node;
    command[1] = (char *)npm;
    for (int i = 1; i < argc; i++) command[i + 1] = argv[i];
    execve(node, command, environ);
    perror("npm");
    return 127;
}
