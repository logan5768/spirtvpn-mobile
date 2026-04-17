#include <jni.h>
#include <unistd.h>
#include <stdlib.h>
#include <signal.h>
#include <sys/wait.h>
#include <errno.h>
#include <fcntl.h>
#include <string.h>

/**
 * Fork and exec tun2socks with the VPN tun fd dup'd to fd 0 (stdin).
 *
 * Java's ProcessBuilder closes all fds except 0/1/2 in child processes,
 * so we can't pass the VPN fd directly. This native helper uses raw
 * fork()+dup2()+execv() to preserve the fd.
 *
 * Uses a pipe with O_CLOEXEC to detect exec failure and capture errno:
 * - On successful exec: pipe write-end auto-closes (CLOEXEC) → parent reads 0 bytes
 * - On failed exec: child writes errno to pipe → parent reads the errno value
 *
 * Returns int[2]: [pid, exec_errno]
 *   pid = child PID (-1 if fork failed)
 *   exec_errno = 0 if exec succeeded, >0 if exec failed (errno value)
 */
JNIEXPORT jintArray JNICALL
Java_com_vpn_client_service_TunnelManager_nativeForkExecTun2Socks(
        JNIEnv *env, jobject thiz,
        jint vpn_fd, jstring j_binary_path, jstring j_proxy_url) {

    jintArray result = (*env)->NewIntArray(env, 2);
    jint buf[2] = {-1, 0};  /* default: pid=-1, errno=0 */

    const char *binary_path = (*env)->GetStringUTFChars(env, j_binary_path, NULL);
    const char *proxy_url = (*env)->GetStringUTFChars(env, j_proxy_url, NULL);

    if (!binary_path || !proxy_url) {
        buf[1] = ENOMEM;
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        if (binary_path) (*env)->ReleaseStringUTFChars(env, j_binary_path, binary_path);
        if (proxy_url) (*env)->ReleaseStringUTFChars(env, j_proxy_url, proxy_url);
        return result;
    }

    /* Create pipe for exec error reporting.
     * O_CLOEXEC ensures the write-end is auto-closed on successful exec. */
    int err_pipe[2];
    if (pipe(err_pipe) < 0) {
        buf[1] = errno;
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        (*env)->ReleaseStringUTFChars(env, j_binary_path, binary_path);
        (*env)->ReleaseStringUTFChars(env, j_proxy_url, proxy_url);
        return result;
    }

    /* Set CLOEXEC on write-end so it auto-closes on successful exec */
    fcntl(err_pipe[1], F_SETFD, FD_CLOEXEC);

    pid_t pid = fork();

    if (pid < 0) {
        /* fork failed */
        buf[1] = errno;
        close(err_pipe[0]);
        close(err_pipe[1]);
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        (*env)->ReleaseStringUTFChars(env, j_binary_path, binary_path);
        (*env)->ReleaseStringUTFChars(env, j_proxy_url, proxy_url);
        return result;
    }

    if (pid == 0) {
        /* ── Child process ── */

        /* Close read-end of error pipe (only parent reads) */
        close(err_pipe[0]);

        /* Make vpn_fd become stdin (fd 0) */
        if (vpn_fd != 0) {
            dup2(vpn_fd, 0);
            close(vpn_fd);
        }

        /* Close all fds except 0 (tun), 1 (stdout), 2 (stderr), err_pipe[1] */
        for (int i = 3; i < 1024; i++) {
            if (i != err_pipe[1]) {
                close(i);
            }
        }

        /* Exec tun2socks */
        execl(binary_path, binary_path,
              "-device", "fd://0",
              "-proxy", proxy_url,
              (char *)NULL);

        /* exec failed — write errno to pipe for parent to read */
        int exec_err = errno;
        write(err_pipe[1], &exec_err, sizeof(exec_err));
        close(err_pipe[1]);
        _exit(127);
    }

    /* ── Parent process ── */

    /* Close write-end (only child writes) */
    close(err_pipe[1]);

    /* Read from pipe:
     *   - 0 bytes  → exec succeeded (CLOEXEC closed the write-end)
     *   - 4 bytes  → exec failed, data is errno */
    int exec_errno = 0;
    ssize_t n = read(err_pipe[0], &exec_errno, sizeof(exec_errno));
    close(err_pipe[0]);

    if (n > 0) {
        /* exec failed — reap the zombie child */
        waitpid(pid, NULL, 0);
        buf[0] = -1;
        buf[1] = exec_errno;
    } else {
        /* exec succeeded (or at least started) */
        buf[0] = (jint)pid;
        buf[1] = 0;
    }

    (*env)->ReleaseStringUTFChars(env, j_binary_path, binary_path);
    (*env)->ReleaseStringUTFChars(env, j_proxy_url, proxy_url);
    (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
    return result;
}

/**
 * Kill a child process by PID.
 */
JNIEXPORT void JNICALL
Java_com_vpn_client_service_TunnelManager_nativeKillProcess(
        JNIEnv *env, jobject thiz, jint pid) {
    if (pid > 0) {
        kill((pid_t)pid, SIGTERM);
        waitpid((pid_t)pid, NULL, WNOHANG);
    }
}

/**
 * Check if a child process is still alive.
 */
JNIEXPORT jboolean JNICALL
Java_com_vpn_client_service_TunnelManager_nativeIsProcessAlive(
        JNIEnv *env, jobject thiz, jint pid) {
    if (pid <= 0) return JNI_FALSE;
    int status;
    pid_t result = waitpid((pid_t)pid, &status, WNOHANG);
    if (result == 0) return JNI_TRUE;   /* still running */
    return JNI_FALSE;                    /* exited or error */
}
