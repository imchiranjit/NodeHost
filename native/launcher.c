// Supervisor for one Node process group. Built with Android NDK, not host gcc.
#define _GNU_SOURCE
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
static volatile sig_atomic_t stopping;
static void request_stop(int sig) { (void)sig; stopping = 1; }
int main(int argc, char **argv) {
    if (argc < 2) return 64;
    int command = 1, shutdown_ticks = 50;
    int controlled = strcmp(argv[1], "--controlled") == 0;
    if (controlled) {
        if (argc < 4) return 64;
        char *end = NULL;
        long timeout = strtol(argv[2], &end, 10);
        if (end == argv[2] || *end || timeout < 100 || timeout > 120000) return 64;
        shutdown_ticks = (int)((timeout + 99) / 100);
        command = 3;
    }
    pid_t parent = getppid();
    if (parent <= 1) return 70;
    struct sigaction sa = {0};
    sa.sa_handler = request_stop;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != parent || stopping) return 70;
    int report_identity = getenv("NODEHOST_REPORT_LAUNCHER_PID") != NULL;
    if (report_identity) {
        fprintf(stderr, "NODEHOST_LAUNCHER_PID=%ld\n", (long)getpid());
        unsetenv("NODEHOST_REPORT_LAUNCHER_PID");
    }
    pid_t child = fork();
    if (child < 0) { perror("fork"); return 71; }
    if (child == 0) {
        signal(SIGTERM, SIG_DFL); signal(SIGINT, SIG_DFL);
        if (setpgid(0, 0) < 0) _exit(72);
        if (controlled) {
            // The parent owns the pipe. A project cannot consume or keep its read end.
            int input = open("/dev/null", O_RDONLY);
            if (input < 0 || dup2(input, STDIN_FILENO) < 0) _exit(74);
            if (input != STDIN_FILENO) close(input);
        }
        if (report_identity) {
            dprintf(STDERR_FILENO, "NODEHOST_CHILD_PID=%ld\n", (long)getpid());
        }
        execv(argv[command], argv + command);
        perror("execv"); _exit(127);
    }
    setpgid(child, child);
    int status = 0, ticks = 0, sent = 0;
    struct timespec delay = {0, 100000000};
    for (;;) {
        // Do not reap until group cleanup. A zombie keeps its PID reserved.
        siginfo_t info = {0};
        if (waitid(P_PID, child, &info, WEXITED | WNOHANG | WNOWAIT) < 0 && errno != EINTR) return 73;
        if (info.si_pid == child) {
            kill(-child, SIGKILL);
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
            return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
        }
        if (controlled && !stopping) {
            struct pollfd control = {STDIN_FILENO, 0, 0};
            if (poll(&control, 1, 0) > 0 && control.revents & (POLLHUP | POLLERR | POLLNVAL)) stopping = 1;
        }
        if (stopping && !sent) { kill(-child, SIGTERM); sent = 1; }
        if (sent && ticks++ >= shutdown_ticks) kill(-child, SIGKILL);
        nanosleep(&delay, NULL);
    }
}
