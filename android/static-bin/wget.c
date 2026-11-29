/*
 * wget — simple HTTP downloader for Android (native binary).
 * Usage: wget [options] <url> [output_file]
 *
 * Common options:
 *   -O <file>        Save output to file
 *   -q               Quiet mode (no output)
 *   -t <tries>       Number of retries (default: 1)
 *   -T <seconds>     Timeout in seconds (default: 30)
 *   -U <agent>       Custom User-Agent string
 *   -h               Show this help
 *
 * Examples:
 *   wget http://example.com/file.txt /sdcard/file.txt
 *   wget -O /sdcard/out.txt http://example.com/file.txt
 *   wget -q http://example.com/file.txt /sdcard/file.txt
 *   wget -t 3 -T 10 http://example.com/file.txt /sdcard/file.txt
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <netdb.h>

#define BUF_SIZE 8192
#define DEFAULT_TIMEOUT 30
#define DEFAULT_TRIES 1

typedef struct {
    char output_file[512];
    int quiet;
    int tries;
    int timeout;
    char user_agent[256];
} WgetConfig;

static void usage(void) {
    fprintf(stderr,
        "wget - simple HTTP downloader for Android\n"
        "Usage: wget [options] <url> [output_file]\n"
        "\n"
        "Common options:\n"
        "  -O <file>        Save output to file\n"
        "  -q               Quiet mode (no output)\n"
        "  -t <tries>       Number of retries (default: 1)\n"
        "  -T <seconds>     Timeout in seconds (default: 30)\n"
        "  -U <agent>       Custom User-Agent string\n"
        "  -h               Show this help\n"
        "\n"
        "Examples:\n"
        "  wget http://example.com/file.txt /sdcard/file.txt\n"
        "  wget -O /sdcard/out.txt http://example.com/file.txt\n"
        "  wget -q http://example.com/file.txt /sdcard/file.txt\n"
        "  wget -t 3 -T 10 http://example.com/file.txt /sdcard/file.txt\n");
}

static void parse_url(const char *url, char *host, int *port, char *path) {
    if (strncmp(url, "http://", 7) == 0) {
        url += 7;
        *port = 80;
    } else if (strncmp(url, "https://", 8) == 0) {
        url += 8;
        *port = 443;
    } else {
        strcpy(host, url);
        *port = 80;
        strcpy(path, "/");
        return;
    }

    const char *slash = strchr(url, '/');
    if (slash) {
        size_t hostlen = (size_t)(slash - url);
        if (hostlen >= 255) hostlen = 255;
        memcpy(host, url, hostlen);
        host[hostlen] = '\0';
        strcpy(path, slash);
    } else {
        strcpy(host, url);
        strcpy(path, "/");
    }

    char *colon = strchr(host, ':');
    if (colon) {
        *colon = '\0';
        *port = atoi(colon + 1);
    }
}

static int send_all(int sock, const char *data, int len) {
    int sent = 0;
    while (sent < len) {
        int n = send(sock, data + sent, len - sent, 0);
        if (n <= 0) return -1;
        sent += n;
    }
    return 0;
}

int main(int argc, char **argv) {
    WgetConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.output_file[0] = '\0';
    cfg.quiet = 0;
    cfg.tries = DEFAULT_TRIES;
    cfg.timeout = DEFAULT_TIMEOUT;
    strcpy(cfg.user_agent, "Wget/8.23.0-android");

    const char *url = NULL;
    const char *outfile_arg = NULL;
    int i = 1;

    while (i < argc) {
        if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            usage();
            return 0;
        } else if (strcmp(argv[i], "-O") == 0 || strcmp(argv[i], "--output-document") == 0) {
            if (i + 1 < argc) {
                strncpy(cfg.output_file, argv[i + 1], sizeof(cfg.output_file) - 1);
                cfg.output_file[sizeof(cfg.output_file) - 1] = '\0';
                i += 2;
            } else {
                fprintf(stderr, "wget: option '-O' requires an argument\n");
                return 1;
            }
        } else if (strcmp(argv[i], "-q") == 0 || strcmp(argv[i], "--quiet") == 0) {
            cfg.quiet = 1;
            i++;
        } else if (strcmp(argv[i], "-t") == 0 || strcmp(argv[i], "--tries") == 0) {
            if (i + 1 < argc) {
                cfg.tries = atoi(argv[i + 1]);
                i += 2;
            } else {
                fprintf(stderr, "wget: option '-t' requires an argument\n");
                return 1;
            }
        } else if (strcmp(argv[i], "-T") == 0 || strcmp(argv[i], "--timeout") == 0) {
            if (i + 1 < argc) {
                cfg.timeout = atoi(argv[i + 1]);
                i += 2;
            } else {
                fprintf(stderr, "wget: option '-T' requires an argument\n");
                return 1;
            }
        } else if (strcmp(argv[i], "-U") == 0 || strcmp(argv[i], "--user-agent") == 0) {
            if (i + 1 < argc) {
                strncpy(cfg.user_agent, argv[i + 1], sizeof(cfg.user_agent) - 1);
                cfg.user_agent[sizeof(cfg.user_agent) - 1] = '\0';
                i += 2;
            } else {
                fprintf(stderr, "wget: option '-U' requires an argument\n");
                return 1;
            }
        } else if (argv[i][0] == '-') {
            fprintf(stderr, "wget: unknown option '%s'\n", argv[i]);
            return 1;
        } else if (!url) {
            url = argv[i];
            i++;
        } else if (!outfile_arg) {
            outfile_arg = argv[i];
            i++;
        } else {
            fprintf(stderr, "wget: unexpected argument '%s'\n", argv[i]);
            return 1;
        }
    }

    if (!url) {
        usage();
        return 1;
    }

    /* Determine output file */
    if (cfg.output_file[0] != '\0') {
        /* -O was used */
    } else if (outfile_arg) {
        strncpy(cfg.output_file, outfile_arg, sizeof(cfg.output_file) - 1);
        cfg.output_file[sizeof(cfg.output_file) - 1] = '\0';
    } else {
        /* Derive from URL */
        const char *fname = strrchr(url, '/');
        if (fname && fname[1]) {
            strncpy(cfg.output_file, fname + 1, sizeof(cfg.output_file) - 1);
            cfg.output_file[sizeof(cfg.output_file) - 1] = '\0';
        } else {
            strcpy(cfg.output_file, "index.html");
        }
    }

    char host[256];
    int port = 80;
    char path[512];
    parse_url(url, host, &port, path);

    int redirect_count = 0;
    char current_url[1024];
    strcpy(current_url, url);

    while (redirect_count <= 5) {
        parse_url(current_url, host, &port, path);

        struct addrinfo hints, *res;
        memset(&hints, 0, sizeof(hints));
        hints.ai_family = AF_INET;
        hints.ai_socktype = SOCK_STREAM;
        char portstr[8];
        snprintf(portstr, sizeof(portstr), "%d", port);
        int rc = getaddrinfo(host, portstr, &hints, &res);
        if (rc != 0) {
            if (!cfg.quiet)
                fprintf(stderr, "wget: cannot resolve %s\n", host);
            return 1;
        }

        int sock = socket(res->ai_family, res->ai_socktype, res->ai_protocol);
        if (sock < 0) {
            if (!cfg.quiet) perror("wget: socket");
            freeaddrinfo(res);
            return 1;
        }

        struct timeval tv;
        tv.tv_sec = cfg.timeout;
        tv.tv_usec = 0;
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        if (connect(sock, res->ai_addr, res->ai_addrlen) < 0) {
            if (!cfg.quiet) perror("wget: connect");
            close(sock);
            freeaddrinfo(res);
            return 1;
        }
        freeaddrinfo(res);

        /* Build HTTP request */
        char req[2048];
        int req_len = snprintf(req, sizeof(req),
            "GET %s HTTP/1.1\r\n"
            "Host: %s\r\n"
            "Connection: close\r\n"
            "User-Agent: %s\r\n"
            "\r\n", path, host, cfg.user_agent);

        if (send_all(sock, req, req_len) < 0) {
            if (!cfg.quiet) perror("wget: send");
            close(sock);
            return 1;
        }

        /* Open output file */
        FILE *out = fopen(cfg.output_file, "wb");
        if (!out) {
            if (!cfg.quiet)
                fprintf(stderr, "wget: cannot create %s\n", cfg.output_file);
            close(sock);
            return 1;
        }

        /* Read response */
        char buf[BUF_SIZE];
        int body_started = 0;
        long total = 0;

        while (1) {
            int n = recv(sock, buf, BUF_SIZE, 0);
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

        if (!cfg.quiet) {
            fprintf(stderr, "saved %ld bytes to %s\n", total, cfg.output_file);
        }

        break;
    }

    return 0;
}
