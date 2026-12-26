// NodeHost PTY broker. stdin carries frames; stdout carries raw terminal bytes.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

extern char **environ;
static volatile sig_atomic_t stopping;
static void stop(int sig) { (void)sig; stopping = 1; }
static void child_event(int sig) { (void)sig; }
static int would_block(void) { return errno == EINTR || errno == EAGAIN; }
static int nonblock(int fd) {
    int flags = fcntl(fd, F_GETFL);
    return flags < 0 ? -1 : fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}
static int dimension(const char *value) {
    char *end;
    long n = strtol(value, &end, 10);
    return end == value || *end || n < 2 || n > 500 ? 0 : (int)n;
}
static unsigned number(const unsigned char *bytes) { return bytes[0] * 256u + bytes[1]; }
static int64_t now_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return now.tv_sec * INT64_C(1000) + now.tv_nsec / 1000000;
}

static void spawn_child(int master, int slave, int report, char **command, const sigset_t *mask) {
    close(master);
    // Keep this path limited to low-level operations up to exec.
    if (setsid() >= 0 && ioctl(slave, TIOCSCTTY, 0) == 0 &&
        dup2(slave, 0) >= 0 && dup2(slave, 1) >= 0 && dup2(slave, 2) >= 0) {
        close(slave);
        struct sigaction reset = {.sa_handler = SIG_DFL};
        sigaction(SIGPIPE, &reset, NULL);
        sigaction(SIGTERM, &reset, NULL);
        sigaction(SIGHUP, &reset, NULL);
        sigaction(SIGCHLD, &reset, NULL);
        sigprocmask(SIG_SETMASK, mask, NULL);
        execve(command[0], command, environ);
    }
    int failure = errno;
    ssize_t ignored = write(report, &failure, sizeof(failure));
    (void)ignored;
    _exit(127);
}

static int relay(int master, pid_t child, const sigset_t *mask) {
    unsigned char input[4099], output[32768];
    size_t received = 0, frame = 3, sent = 3, out_pos = 0, out_end = 0;
    int eof = 0, exited = 0, failed = 0;
    int64_t deadline = 0;
    while (!stopping) {
        siginfo_t info = {0};
        if (!exited && waitid(P_PID, child, &info, WEXITED | WNOHANG | WNOWAIT) == 0 && info.si_pid == child) {
            exited = 1;
            deadline = now_ms() + 1000;
            // The unreaped leader keeps the primary process group ID reserved.
            kill(-child, SIGKILL);
        }
        if (exited && ((eof && out_pos == out_end) || now_ms() >= deadline)) break;
        int writing = received == frame && frame > 3;
        struct pollfd fds[] = {
            {STDIN_FILENO, exited ? 0 : (writing ? 0 : POLLIN), 0},
            {master, (short)((!eof && out_pos == out_end ? POLLIN : 0) |
                (!exited && writing && input[0] == 'I' ? POLLOUT : 0)), 0},
            {STDOUT_FILENO, out_pos < out_end ? POLLOUT : 0, 0},
        };
        if (eof && !writing) fds[1].fd = -1;
        struct timespec timeout = {0, 100000000};
        int ready = ppoll(fds, 3, exited ? &timeout : NULL, mask);
        if (ready < 0) {
            if (errno == EINTR) continue;
            failed = 1;
            break;
        }
        if (fds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) break;
        if (fds[2].revents & (POLLHUP | POLLERR | POLLNVAL)) break;
        if (!exited && fds[0].revents & POLLIN) {
            ssize_t n = read(0, input + received, frame - received);
            if (n == 0) break;
            if (n < 0 && !would_block()) { failed = 1; break; }
            if (n > 0) received += (size_t)n;
            if (received == 3) {
                unsigned length = number(input + 1);
                if (!length || length > sizeof(input) - 3 ||
                    (input[0] != 'I' && (input[0] != 'R' || length != 4))) {
                    failed = 1;
                    break;
                }
                frame = 3 + length;
            }
        }
        if (!exited && received == frame) {
            if (input[0] == 'R') {
                unsigned columns = number(input + 3), rows = number(input + 5);
                if (columns < 2 || columns > 500 || rows < 2 || rows > 500) { failed = 1; break; }
                struct winsize size = {.ws_col = columns, .ws_row = rows};
                if (ioctl(master, TIOCSWINSZ, &size) < 0) { failed = 1; break; }
                sent = frame;
            } else if (fds[1].revents & POLLOUT) {
                ssize_t n = write(master, input + sent, frame - sent);
                if (n < 0 && !would_block()) { failed = 1; break; }
                if (n > 0) sent += (size_t)n;
            }
            if (sent == frame) { received = 0; frame = sent = 3; }
        }
        if (out_pos < out_end && fds[2].revents & POLLOUT) {
            ssize_t n = write(1, output + out_pos, out_end - out_pos);
            if (n < 0 && !would_block()) { failed = 1; break; }
            if (n > 0) out_pos += (size_t)n;
        }
        if (!eof && out_pos == out_end && fds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(master, output, sizeof(output));
            if (n == 0 || (n < 0 && errno == EIO)) eof = 1;
            else if (n < 0 && !would_block()) { failed = 1; break; }
            else if (n > 0) { out_pos = 0; out_end = (size_t)n; }
        }
    }

    // The kernel hangs up the controlling terminal when the master closes.
    close(master);
    if (!exited) {
        kill(-child, SIGTERM);
        const struct timespec delay = {0, 15000000};
        for (int tick = 0; tick < 20; ++tick) {
            siginfo_t info = {0};
            if (waitid(P_PID, child, &info, WEXITED | WNOHANG | WNOWAIT) == 0 && info.si_pid == child) break;
            nanosleep(&delay, NULL);
        }
        kill(-child, SIGKILL);
        // Also covers a setup failure before setsid.
        kill(child, SIGKILL);
    }
    int status;
    pid_t reaped;
    do { reaped = waitpid(child, &status, 0); } while (reaped < 0 && errno == EINTR);
    if (reaped != child || failed) return 74;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

int main(int argc, char **argv) {
    if (argc < 4 || argv[3][0] != '/') return 64;
    int columns = dimension(argv[1]), rows = dimension(argv[2]);
    if (!columns || !rows) return 64;

    pid_t parent = getppid();
    struct sigaction handler = {.sa_handler = stop};
    struct sigaction ignore = {.sa_handler = SIG_IGN};
    struct sigaction child_handler = {.sa_handler = child_event, .sa_flags = SA_NOCLDSTOP};
    sigaction(SIGTERM, &handler, NULL);
    sigaction(SIGHUP, &handler, NULL);
    sigaction(SIGPIPE, &ignore, NULL);
    sigaction(SIGCHLD, &child_handler, NULL);
    sigset_t blocked, original;
    sigemptyset(&blocked);
    sigaddset(&blocked, SIGCHLD);
    sigaddset(&blocked, SIGTERM);
    sigaddset(&blocked, SIGHUP);
    sigprocmask(SIG_BLOCK, &blocked, &original);
    if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != parent) return 70;

    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    char path[128];
    int slave = -1, report[2];
    struct winsize size = {.ws_col = columns, .ws_row = rows};
    if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0 ||
        ptsname_r(master, path, sizeof(path)) != 0 ||
        (slave = open(path, O_RDWR | O_NOCTTY | O_CLOEXEC)) < 0 ||
        ioctl(slave, TIOCSWINSZ, &size) < 0 || nonblock(0) < 0 || nonblock(1) < 0 ||
        pipe2(report, O_CLOEXEC) < 0) {
        dprintf(2, "PTY_CREATION_FAILED %d\n", errno);
        return 71;
    }
    struct termios attributes;
    if (tcgetattr(slave, &attributes) < 0) return 71;
    attributes.c_iflag |= ICRNL | IUTF8;
    attributes.c_lflag |= ICANON | ISIG | ECHO;
    attributes.c_cc[VINTR] = 3;
    attributes.c_cc[VEOF] = 4;
    attributes.c_cc[VSUSP] = 26;
    if (tcsetattr(slave, TCSANOW, &attributes) < 0) return 71;

    pid_t child = fork();
    if (child == 0) {
        close(report[0]);
        spawn_child(master, slave, report[1], argv + 3, &original);
    }
    close(slave);
    close(report[1]);
    if (child < 0) return 72;
    int failure;
    ssize_t count;
    do { count = read(report[0], &failure, sizeof(failure)); } while (count < 0 && errno == EINTR);
    close(report[0]);
    if (count != 0) {
        dprintf(2, "PTY_EXEC_FAILED %d\n", count == sizeof(failure) ? failure : EIO);
        close(master);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
        return 127;
    }
    dprintf(2, "PTY_READY %ld\n", (long)child);
    close(2);
    return relay(master, child, &original);
}
