// Supervisor for one Node process group. Built with Android NDK, not host gcc.
#define _GNU_SOURCE
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <errno.h>
#include <stdio.h>
#include <time.h>
static volatile sig_atomic_t stopping;
static void request_stop(int sig) { (void)sig; stopping = 1; }
int main(int argc, char **argv) {
    if (argc < 2) return 64;
    pid_t parent = getppid();
    if (parent <= 1) return 70;
    struct sigaction sa = {0};
    sa.sa_handler = request_stop;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != parent || stopping) return 70;
    pid_t child = fork();
    if (child < 0) { perror("fork"); return 71; }
    if (child == 0) {
        signal(SIGTERM, SIG_DFL); signal(SIGINT, SIG_DFL);
        if (setpgid(0, 0) < 0) _exit(72);
        execv(argv[1], argv + 1);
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
        if (stopping && !sent) { kill(-child, SIGTERM); sent = 1; }
        if (sent && ++ticks >= 50) kill(-child, SIGKILL);
        nanosleep(&delay, NULL);
    }
}
