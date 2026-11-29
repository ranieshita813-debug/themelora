/*
 * libmalorapty — allocate a PTY and start an interactive shell, exposed via JNI.
 *
 * Built into RemoteTerminal.apk so the WebSocket shell server gives the remote
 * /system/bin/sh a real controlling terminal instead of running it tty-less,
 * which produced "can't find tty fd" and no interactive input.
 *
 *   long startShell(String workdir, String[] envp)
 *       returns a packed long: low 32 bits = master fd, high 32 bits = child pid.
 *       The child execs /system/bin/sh -i with the slave as its controlling
 *       terminal and stdin/stdout/stderr.
 */
#include <jni.h>

#include <fcntl.h>
#include <pty.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#ifndef TIOCSCTTY
#define TIOCSCTTY 0x5431L
#endif

static char **copy_envp(JNIEnv *env, jobjectArray envp) {
    jsize n = (*env)->GetArrayLength(env, envp);
    char **out = (char **)calloc((size_t)n + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < n; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, envp, i);
        const char *s = (*env)->GetStringUTFChars(env, js, NULL);
        size_t len = strlen(s) + 1;
        out[i] = (char *)malloc(len);
        if (!out[i]) {
            for (jsize j = 0; j < i; j++) free(out[j]);
            free(out);
            (*env)->ReleaseStringUTFChars(env, js, s);
            return NULL;
        }
        memcpy(out[i], s, len);
        (*env)->ReleaseStringUTFChars(env, js, s);
    }
    return out;
}

static void free_envp(char **envp) {
    if (!envp) return;
    for (int i = 0; envp[i]; i++) free(envp[i]);
    free(envp);
}

JNIEXPORT jint JNICALL
Java_com_example_rt_PtyHelper_setWinsize(JNIEnv *env, jclass cls,
                                         jint master, jint rows, jint cols) {
	struct winsize ws;
	ws.ws_row = (unsigned short)rows;
	ws.ws_col = (unsigned short)cols;
	ws.ws_xpixel = 0;
	ws.ws_ypixel = 0;
	if (ioctl(master, TIOCSWINSZ, &ws) != 0) {
		return -1;
	}
	return 0;
}

JNIEXPORT jlong JNICALL
Java_com_example_rt_PtyHelper_startShell(JNIEnv *env, jclass cls,
                                         jstring workdir, jobjectArray envp) {
    int master = -1, slave = -1;
    char tty_name[64];

    if (openpty(&master, &slave, tty_name, NULL, NULL) != 0) {
        return -1L;
    }

    const char *wd = (*env)->GetStringUTFChars(env, workdir, NULL);
    char **environ = copy_envp(env, envp);

    pid_t pid = fork();
    if (pid < 0) {
        close(master);
        close(slave);
        if (environ) free_envp(environ);
        if (wd) (*env)->ReleaseStringUTFChars(env, workdir, wd);
        return -1L;
    }

    if (pid == 0) {
        /* Child: become session leader, acquire controlling tty, exec the shell. */
        setsid();
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close(master);

        signal(SIGINT, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGHUP, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);

        if (wd) {
            (void)chdir(wd);
        }

        const char *argv0 = "/system/bin/sh";
        char *argv[] = {(char *)argv0, (char *)"-i", NULL};
        execve(argv0, argv, environ);
        _exit(127);
    }

    /* Parent: close the slave, keep the master. */
    close(slave);
    if (environ) free_envp(environ);
    if (wd) (*env)->ReleaseStringUTFChars(env, workdir, wd);

    /* Pack master (low 32) and pid (high 32). */
    return ((jlong)(unsigned int)pid << 32) | (jlong)(unsigned int)master;
}
