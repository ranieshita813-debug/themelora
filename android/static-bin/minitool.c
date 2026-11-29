/*
 * minitool — small multi-call native binary for Android.
 * Provides: echo, cat, download (HTTP GET), help
 * Compile: aarch64-linux-android-clang -static -O2 -o minitool minitool.c
 * Bundled into RemoteTerminal.apk assets/bin/minitool
 * Usage:
 *   minitool echo hello world
 *   minitool cat /sdcard/file.txt
 *   minitool download https://example.com/file.zip /sdcard/file.zip
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <netdb.h>

static void print_help(void) {
    printf(
        "minitool — small multi-call tool for Android\n"
        "Usage: minitool <command> [args...]\n"
        "\n"
        "Commands:\n"
        "  echo [text...]           Print text to stdout\n"
        "  cat <file>               Print file contents\n"
        "  download <url> <out>     Download a file via HTTP GET\n"
        "  help                     Show this help\n"
    );
}

static int cmd_echo(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        if (i > 1) putchar(' ');
        fputs(argv[i], stdout);
    }
    putchar('\n');
    return 0;
}

static int cmd_cat(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: minitool cat <file>\n");
        return 1;
    }
    FILE *f = fopen(argv[1], "rb");
    if (!f) {
        fprintf(stderr, "cannot open: %s\n", argv[1]);
        return 1;
    }
    int c;
    while ((c = fgetc(f)) != EOF) putchar(c);
    fclose(f);
    return 0;
}

/* Minimal HTTP GET downloader. Supports http://host:port/path */
static int cmd_download(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: minitool download <url> <output_file>\n");
        return 1;
    }
    const char *url = argv[1];
    const char *outfile = argv[2];

    /* Parse http://host:port/path */
    if (strncmp(url, "http://", 7) != 0) {
        fprintf(stderr, "only http:// URLs supported\n");
        return 1;
    }
    const char *host_start = url + 7;
    const char *slash = strchr(host_start, '/');
    char host[256];
    int port = 80;
    const char *path = "/";
    if (slash) {
        size_t hostlen = slash - host_start;
        if (hostlen >= sizeof(host)) hostlen = sizeof(host) - 1;
        memcpy(host, host_start, hostlen);
        host[hostlen] = '\0';
        path = slash;
    } else {
        strncpy(host, host_start, sizeof(host) - 1);
        host[sizeof(host) - 1] = '\0';
    }

    /* Optional port */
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
        fprintf(stderr, "cannot resolve: %s\n", host);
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

    /* Read response and write to file */
    FILE *out = fopen(outfile, "wb");
    if (!out) {
        fprintf(stderr, "cannot create: %s\n", outfile);
        close(sock);
        return 1;
    }

    char buf[4096];
    int body_started = 0;
    int total = 0;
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
    printf("downloaded %d bytes to %s\n", total, outfile);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        print_help();
        return 1;
    }
    if (strcmp(argv[1], "echo") == 0) return cmd_echo(argc, argv);
    if (strcmp(argv[1], "cat") == 0) return cmd_cat(argc, argv);
    if (strcmp(argv[1], "download") == 0) return cmd_download(argc, argv);
    if (strcmp(argv[1], "help") == 0 || strcmp(argv[1], "--help") == 0) {
        print_help();
        return 0;
    }
    fprintf(stderr, "unknown command: %s\n", argv[1]);
    print_help();
    return 1;
}
