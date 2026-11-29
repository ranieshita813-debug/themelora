/*
 * wget — simple HTTP GET downloader for Android (native binary).
 * Usage: wget <url> <output_file>
 *   Downloads URL and saves to output_file.
 * Compile: aarch64-linux-android-clang -O2 -o wget wget.c
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <netdb.h>

static void usage(void) {
    fprintf(stderr, "Usage: wget <url> <output_file>\n");
    fprintf(stderr, "  Example: wget http://example.com/file.txt /sdcard/file.txt\n");
}

int main(int argc, char **argv) {
    if (argc < 3) {
        usage();
        return 1;
    }

    const char *url = argv[1];
    const char *outfile = argv[2];

    /* Only http:// supported */
    if (strncmp(url, "http://", 7) != 0) {
        fprintf(stderr, "error: only http:// URLs supported\n");
        return 1;
    }

    const char *host_start = url + 7;
    const char *slash = strchr(host_start, '/');
    char host[256];
    int port = 80;
    const char *path = "/";

    if (slash) {
        size_t hostlen = (size_t)(slash - host_start);
        if (hostlen >= sizeof(host)) hostlen = sizeof(host) - 1;
        memcpy(host, host_start, hostlen);
        host[hostlen] = '\0';
        path = slash;
    } else {
        strncpy(host, host_start, sizeof(host) - 1);
        host[sizeof(host) - 1] = '\0';
    }

    char *colon = strchr(host, ':');
    if (colon) {
        *colon = '\0';
        port = atoi(colon + 1);
    }

    /* Resolve host */
    struct addrinfo hints, *res;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    char portstr[8];
    snprintf(portstr, sizeof(portstr), "%d", port);
    int rc = getaddrinfo(host, portstr, &hints, &res);
    if (rc != 0) {
        fprintf(stderr, "error: cannot resolve %s\n", host);
        return 1;
    }

    int sock = socket(res->ai_family, res->ai_socktype, res->ai_protocol);
    if (sock < 0) {
        perror("socket");
        freeaddrinfo(res);
        return 1;
    }

    if (connect(sock, res->ai_addr, res->ai_addrlen) < 0) {
        perror("connect");
        close(sock);
        freeaddrinfo(res);
        return 1;
    }
    freeaddrinfo(res);

    /* Send HTTP request */
    char req[1024];
    int req_len = snprintf(req, sizeof(req),
        "GET %s HTTP/1.1\r\n"
        "Host: %s\r\n"
        "Connection: close\r\n"
        "\r\n", path, host);
    if (send(sock, req, req_len, 0) < 0) {
        perror("send");
        close(sock);
        return 1;
    }

    /* Read response, strip headers, write body to file */
    FILE *out = fopen(outfile, "wb");
    if (!out) {
        fprintf(stderr, "error: cannot create %s\n", outfile);
        close(sock);
        return 1;
    }

    char buf[4096];
    int body_started = 0;
    long total = 0;
    while (1) {
        int n = recv(sock, buf, sizeof(buf), 0);
        if (n <= 0) break;
        if (!body_started) {
            char *body = strstr(buf, "\r\n\r\n");
            if (body) {
                body += 4;
                int bodylen = n - (int)(body - buf);
                fwrite(body, 1, bodylen, out);
                total += bodylen;
                body_started = 1;
            }
        } else {
            fwrite(buf, 1, n, out);
            total += n;
        }
    }
    fclose(out);
    close(sock);
    printf("saved %ld bytes to %s\n", total, outfile);
    return 0;
}
