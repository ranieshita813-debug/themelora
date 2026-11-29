package com.example.rt;

import org.json.JSONObject;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Environment;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Strips NUL (0x00) characters from strings before they are passed to native
 * APIs (exec, File, etc.) which reject them with "null character not allowed".
 */
final class NullSanitizer {
    private NullSanitizer() {}

    static String strip(String s) {
        if (s == null) {
            return null;
        }
        return s.replace("\0", "");
    }
}

/**
 * Small HTTP + WebSocket server with no external libraries.
 *
 *   ws://host:PORT/shell           WebSocket shell (first text frame must be
 *                                   {"type":"auth","token":...})
 *   GET /cmd?cmd=...               run a command via /system/bin/sh -c,
 *                                   Authorization: Bearer <token>
 *   GET /install?apk=...           install an APK via pm
 *   GET /ui?token=...              terminal UI (legacy query-token auth)
 *   GET /files?token=...           list of images in the app folder
 *   GET /files/NAME?token=...      one image
 *
 * <p>Authentication:
 *   - /shell (WebSocket): first text frame must be
 *     {@code {"type":"auth","token":...}} (unchanged).
 *   - /cmd: Authorization: Bearer <token> header.
 *   - /ui, /files: query parameter ?token=... (legacy, for browser UI).
 *
 * <p>Command execution:
 *   - If setup is READY, commands run inside the rootfs through proot.
 *   - Otherwise, commands run on the host via /system/bin/sh -c.
 */
public class ShellServer {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B13";
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final List<String> IMAGE_EXT = Arrays.asList("jpg", "jpeg", "png", "gif", "webp");

    private final String token;
    private final File dir;
    private final int port;
    private final Context ctx;
    private final SetupManager setupMgr;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket server;
    private int cmdTimeoutSeconds = SetupConstants.DEFAULT_CMD_TIMEOUT_SECONDS;
    private String bindAddr = "0.0.0.0";

    public ShellServer(Context ctx, String token, File dir, int port,
                       SetupManager setupMgr) {
        this.ctx = ctx;
        this.token = token;
        this.dir = dir;
        this.port = port;
        this.setupMgr = setupMgr;
    }

    /** Set the bind address. Defaults to 0.0.0.0 (all interfaces). */
    public void setBindAddress(String addr) {
        this.bindAddr = addr;
    }

    /** Directory where jniLibs/<abi>/lib<name>.so is installed as an executable file. */
    private String nativeDir() {
        return ctx.getApplicationInfo().nativeLibraryDir;
    }

    /** Returns the path to the bundled proot binary, or null if missing. */
    public File getProotBinary() {
        File nd = new File(nativeDir());
        if (nd != null && nd.exists()) {
            File[] libs = nd.listFiles();
            if (libs != null) {
                for (File f : libs) {
                    if (f.getName().equals("libproot.so") && f.canExecute()) {
                        return f;
                    }
                }
            }
        }
        return null;
    }

    /** Environment for every shell this server starts (/cmd and the WebSocket PTY). */
    private String[] shellEnv(boolean useRootfs) {
        if (useRootfs && setupMgr.isSetupReadyAndCurrent(SetupConstants.ROOTFS_VERSION)) {
            File rootfs = setupMgr.getRootfsDir();
            return new String[] {
                    "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "HOME=/root",
                    "TERM=xterm-256color",
                    "TMPDIR=" + new File(dir, "tmp").getAbsolutePath(),
                    "PROOT_ROOTFS=" + rootfs.getAbsolutePath(),
            };
        }
        return new String[] {
                "PATH=" + nativeDir() + ":/system/bin:/system/xbin:/vendor/bin:/data/local/tmp",
                "HOME=" + dir.getAbsolutePath(),
                "TERM=xterm-256color",
                "TMPDIR=" + new File(dir, "tmp").getAbsolutePath(),
                // Interactive sh (the PTY shell) reads $ENV on startup.
                "ENV=" + new File(dir, "shell_rc.sh").getAbsolutePath(),
        };
    }

    /** Wget shim used only when no bundled wget is present; built on curl. */
    private static final String WGET_SHIM =
            "wget() { out=; url=; q=; while [ $# -gt 0 ]; do case \"$1\" in\n" +
            "  -O) out=\"$2\"; shift;; -q) q=-s;; -*) ;; *) url=\"$1\";; esac; shift; done\n" +
            "  if [ -n \"$out\" ]; then curl -fL $q -o \"$out\" \"$url\"; else curl -fL $q -O \"$url\"; fi; }\n";

    /**
     * Writes shell_rc.sh. Each bundled lib<NAME>.so in the native library dir becomes a
     * shell function NAME that runs it, so "curl ..." works. Nothing is copied to shared
     * storage, which is mounted noexec on modern Android.
     */
    private void writeShellRc() throws IOException {
        new File(dir, "tmp").mkdirs();
        StringBuilder rc = new StringBuilder("# generated by ShellServer; do not edit\n");
        boolean hasWget = false;
        File[] libs = new File(nativeDir()).listFiles();
        if (libs != null) {
            for (File f : libs) {
                String n = f.getName();
                if (!n.startsWith("lib") || !n.endsWith(".so") || !f.canExecute()) continue;
                String name = n.substring(3, n.length() - 3);
                if (!name.matches("[A-Za-z0-9_-]+")) continue;
                if (name.equals("wget")) hasWget = true;
                rc.append(name).append("() { '").append(f.getAbsolutePath()).append("' \"$@\"; }\n");
            }
        }
        if (!hasWget) {
            rc.append(WGET_SHIM);
        }
        Files.write(new File(dir, "shell_rc.sh").toPath(), rc.toString().getBytes(StandardCharsets.UTF_8));
    }

    public void setCmdTimeoutSeconds(int seconds) {
        this.cmdTimeoutSeconds = Math.max(1, Math.min(seconds, SetupConstants.MAX_CMD_TIMEOUT_SECONDS));
    }

    public int getCmdTimeoutSeconds() {
        return cmdTimeoutSeconds;
    }

    public void start() throws IOException {
        writeShellRc();
        server = new ServerSocket();
        server.setReuseAddress(true);
        // Bind to all interfaces by default so remote hosts can connect.
        server.bind(new InetSocketAddress(bindAddr, port));
        running = true;
        pool.execute(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> handle(s));
                } catch (IOException e) {
                    break;
                }
            }
        });
    }

    public void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    // ---------- HTTP and dispatch ----------

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null) return;

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];

            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }

            if ("/shell".equals(path) && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                handshake(headers, out);
                websocketSession(s, in, out);
                return;
            }

            if (!"GET".equals(method)) {
                send(out, 405, "text/plain", "method not allowed");
                return;
            }

            // Authentication
            if ("/cmd".equals(path)) {
                // Bearer token from Authorization header, fallback to query param
                String given = null;
                String authHeader = headers.get("authorization");
                if (authHeader != null && authHeader.startsWith("Bearer ")) {
                    given = NullSanitizer.strip(authHeader.substring("Bearer ".length()).trim());
                }
                if (given == null) {
                    given = NullSanitizer.strip(queryParam(query, "token"));
                }
                if (!authOk(given)) {
                    send(out, 401, "text/plain", "unauthorized");
                    return;
                }
                String cmd = NullSanitizer.strip(queryParam(query, "cmd"));
                if (cmd == null || cmd.isEmpty()) {
                    serveCmdUi(out);
                } else {
                    runCommand(out, cmd);
                }
                return;
            }

            // Legacy query-token auth for /ui, /files (browser UI)
            if (!authOk(NullSanitizer.strip(queryParam(query, "token")))) {
                send(out, 401, "text/plain", "unauthorized");
                return;
            }

            if ("/install".equals(path)) {
                String apk = queryParam(query, "apk");
                if (apk == null || apk.isEmpty()) {
                    send(out, 400, "text/plain", "missing apk path");
                    return;
                }
                runCommand(out, "pm install -r " + apk);
            } else if ("/ui".equals(path)) {
                serveUi(out, queryParam(query, "token"));
            } else if ("/files".equals(path)) {
                listFiles(out, queryParam(query, "token"));
            } else if (path.startsWith("/files/")) {
                serveFile(out, path.substring("/files/".length()));
            } else {
                send(out, 404, "text/plain", "not found");
            }
        } catch (Exception ignored) {
            // connection dropped or malformed request
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean authOk(String given) {
        if (given == null || token == null) {
            return false;
        }
        return MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    private void listFiles(OutputStream out, String tok) throws IOException {
        StringBuilder html = new StringBuilder(
                "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>" +
                "<title>Files</title><body style='background:#111;color:#eee;font-family:sans-serif'>" +
                "<h3>Files</h3><ul>");
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files);
            for (File f : files) {
                if (f.isFile()) {
                    html.append("<li><a style='color:#8cf' href='/files/").append(f.getName())
                            .append("?token=").append(tok).append("'>")
                            .append(f.getName()).append("</a> (").append(f.length()).append(" bytes)</li>");
                }
            }
        }
        html.append("</ul></body>");
        send(out, 200, "text/html; charset=utf-8", html.toString());
    }

    /**
     * Runs a command. If setup is READY, runs inside the rootfs through proot;
     * otherwise runs on the host via /system/bin/sh -c.
     */
    private void runCommand(OutputStream out, String cmd) throws IOException {
        cmd = NullSanitizer.strip(cmd);
        if (cmd == null || cmd.isEmpty()) {
            send(out, 400, "text/plain", "missing cmd");
            return;
        }

        boolean useRootfs = setupMgr.isSetupReadyAndCurrent(SetupConstants.ROOTFS_VERSION);
        File proot = useRootfs ? getProotBinary() : null;

        if (useRootfs && proot == null) {
            send(out, 500, "text/plain", "setup is READY but proot binary is missing");
            return;
        }

        String fullCmd;
        if (useRootfs) {
            // Load bundled-binary functions (curl, wget...) and merge stderr into stdout.
            // shell_rc.sh is sourced inside the rootfs.
            fullCmd = ". '" + new File(dir, "shell_rc.sh").getAbsolutePath()
                    + "' 2>/dev/null; " + cmd + " 2>&1";
            String[] envp = shellEnv(true);
            runProotCommand(out, proot, fullCmd, envp);
        } else {
            fullCmd = cmd + " 2>&1";
            String[] envp = shellEnv(false);
            runHostCommand(out, fullCmd, envp);
        }
    }

    /** Run a command on the host via /system/bin/sh -c. */
    private void runHostCommand(OutputStream out, String fullCmd, String[] envp)
            throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int code;
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[] { "/system/bin/sh", "-c", fullCmd },
                    envp,
                    dir);
            final ByteArrayOutputStream finalBuf = buf;
            Thread drain = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    drain(in, finalBuf);
                } catch (IOException ignored) {
                }
            });
            drain.setDaemon(true);
            drain.start();

            boolean finished = p.waitFor(cmdTimeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                try {
                    p.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                send(out, 504, "text/plain", "command timed out after " + cmdTimeoutSeconds + "s");
                return;
            }
            try {
                drain.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            code = p.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(out, 500, "text/plain", "interrupted");
            return;
        } catch (IOException e) {
            send(out, 500, "text/plain", "command failed to start: " + e.getMessage());
            return;
        }

        String body = code + "\n" + new String(buf.toByteArray(), StandardCharsets.UTF_8);
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    /** Run a command inside the rootfs through proot. */
    private void runProotCommand(OutputStream out, File proot, String fullCmd,
                                 String[] envp) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int code;
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[] {
                            proot.getAbsolutePath(),
                            "-r", setupMgr.getRootfsDir().getAbsolutePath(),
                            "-0",
                            "-b", "/dev",
                            "-b", "/proc",
                            "-b", "/sys",
                            "-w", "/root",
                            "-b", setupMgr.getFilesDir().getAbsolutePath() + ":/home/app",
                            "/usr/bin/env", "-i",
                            "HOME=/root",
                            "TERM=xterm-256color",
                            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                            "/bin/sh", "-l", "-c", fullCmd
                    },
                    envp,
                    null);
            final ByteArrayOutputStream finalBuf = buf;
            Thread drain = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    drain(in, finalBuf);
                } catch (IOException ignored) {
                }
            });
            drain.setDaemon(true);
            drain.start();

            boolean finished = p.waitFor(cmdTimeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                try {
                    p.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                send(out, 504, "text/plain", "command timed out after " + cmdTimeoutSeconds + "s");
                return;
            }
            try {
                drain.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            code = p.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(out, 500, "text/plain", "interrupted");
            return;
        } catch (IOException e) {
            send(out, 500, "text/plain", "command failed to start: " + e.getMessage());
            return;
        }

        String body = code + "\n" + new String(buf.toByteArray(), StandardCharsets.UTF_8);
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void serveUi(OutputStream out, String tok) throws IOException {
        if (!authOk(tok)) {
            send(out, 401, "text/plain", "unauthorized");
            return;
        }
        String page = UI_PAGE.replace("{{TOKEN}}", tok);
        byte[] b = page.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    // Terminal UI served at /ui?token=... — connects via WebSocket to /shell on the same host.
    private static final String UI_PAGE =
            "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>Terminal — remote-shell</title>" +
            "<link rel=\"preconnect\" href=\"https://fonts.gstatic.com\" crossorigin>" +
            "<link rel=\"stylesheet\" href=\"https://fonts.googleapis.com/css2?family=Ubuntu+Mono:wght@400;700&family=Ubuntu:wght@400;500;700&display=swap\">" +
            "<script src=\"https://cdn.jsdelivr.net/npm/@xterm/xterm@5.5.0/css/xterm.css\"></script>" +
            "<script src=\"https://cdn.jsdelivr.net/npm/@xterm/xterm@5.5.0/lib/xterm.js\"></script>" +
            "<script src=\"https://cdn.jsdelivr.net/npm/@xterm/addon-fit@0.10.0/lib/addon-fit.js\"></script>" +
            "<style>" +
            "* { box-sizing: border-box; } html, body { margin: 0; height: 100%; background: #300a24; color: #eeeeec; overflow: hidden; font-family: \"Ubuntu\", system-ui, sans-serif; display: flex; flex-direction: column; }" +
            "#headerbar { flex: 0 0 auto; height: 40px; display: grid; grid-template-columns: 1fr auto 1fr; align-items: center; padding: 0 8px; background: #3c3b37; border-bottom: 1px solid #242320; user-select: none; }" +
            ".hb-side { display: flex; align-items: center; gap: 6px; } .hb-side.right { justify-content: flex-end; }" +
            ".title { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 500; min-width: 0; max-width: 60vw; }" +
            ".title .host { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; } .title .sub { color: #b4b2aa; font-weight: 400; white-space: nowrap; }" +
            ".title .dot { width: 8px; height: 8px; border-radius: 50%; background: #b4b2aa; flex: 0 0 auto; }" +
            ".title .dot[data-s=\"connected\"] { background: #8ae234; } .title .dot[data-s=\"connecting\"] { background: #fce94f; animation: blink 1.2s steps(2, start) infinite; } .title .dot[data-s=\"closed\"] { background: #ef2929; }" +
            "@keyframes blink { to { opacity: 0.25; } }" +
            ".btn { font: 500 13px/1 \"Ubuntu\", system-ui, sans-serif; color: #eeeeec; background: transparent; border: 1px solid transparent; border-radius: 6px; padding: 7px 12px; cursor: pointer; } .btn:hover { background: #4d4c47; } .btn:disabled { color: #7c7b75; cursor: default; }" +
            ".btn.primary { background: #4e9a06; border-color: #3b7504; } .btn.primary:hover { background: #5cb008; } .btn.primary:disabled { background: #3c3b37; border-color: transparent; }" +
            ".wc { width: 26px; height: 26px; border-radius: 50%; border: 1px solid #1a1a18; background: #55544e; color: #eeeeec; font: 700 12px/1 \"Ubuntu\", system-ui, sans-serif; padding: 0; cursor: pointer; display: inline-flex; align-items: center; justify-content: center; } .wc:hover { background: #66655e; } .wc.close:hover { background: #c01c28; }" +
            "#screen { flex: 1; min-height: 0; padding: 6px 8px 4px 10px; } #term { width: 100%; height: 100%; }" +
            ".xterm .xterm-viewport::-webkit-scrollbar { width: 10px; } .xterm .xterm-viewport::-webkit-scrollbar-track { background: transparent; }" +
            ".xterm .xterm-viewport::-webkit-scrollbar-thumb { background: #5b4658; border-radius: 5px; }" +
            ".panel { position: absolute; top: 10px; left: 10px; right: 10px; max-width: 420px; background: #1a1a18; border: 1px solid #333; border-radius: 8px; padding: 12px; z-index: 10; }" +
            ".panel h2 { margin: 0 0 8px; font-size: 13px; color: #8ae234; } .panel p { margin: 0 0 10px; font-size: 12px; color: #b4b2aa; }" +
            ".panel input { width: 100%; padding: 6px 8px; margin-bottom: 6px; background: #0b0c0c; border: 1px solid #333; color: #eee; border-radius: 4px; font-family: inherit; font-size: 12px; box-sizing: border-box; }" +
            ".panel .row { display: flex; gap: 6px; margin-bottom: 6px; } .panel .btn { flex: 1; }" +
            ".panel .mono { font-family: \"Ubuntu Mono\", monospace; font-size: 11px; word-break: break-all; }" +
            "</style></head><body>" +
            "<div class=\"panel\">" +
            "<h2>Remote Terminal</h2>" +
            "<p id=\"wsurl\" class=\"mono\"></p>" +
            "<p>Token (already in URL): <span class=\"mono\">{{TOKEN}}</span></p>" +
            "<div class=\"row\"><button class=\"btn primary\" id=\"btnConnect\">Connect</button><button class=\"btn\" id=\"btnDisconnect\" disabled>Disconnect</button></div>" +
            "<div id=\"status\" style=\"font-size:11px;color:#b4b2aa;margin-top:6px;\">· not connected</div>" +
            "</div>" +
            "<div id=\"screen\"><div id=\"term\"></div></div>" +
            "<script>" +
            "const DEFAULT_PATH = window.location.pathname === \"/ui\" ? \"/shell\" : window.location.pathname;" +
            "const PROTO = location.protocol === \"https:\" ? \"wss\" : \"ws\";" +
            "const WS_URL = PROTO + \"://\" + location.host + DEFAULT_PATH.replace(\"/ui\", \"/shell\");" +
            "document.getElementById('wsurl').textContent = WS_URL;" +
            "const term = new Terminal({cursorBlink: true, cursorStyle: 'block', fontFamily: '\"Ubuntu Mono\", \"DejaVu Sans Mono\", ui-monospace, monospace', fontSize: 14, lineHeight: 1.15, scrollback: 10000, convertEol: true, allowProposedApi: true, theme: {background: '#300a24', foreground: '#eeeeec', cursor: '#eeeeec', cursorAccent: '#300a24', selectionBackground: '#5e3c58', selectionForeground: '#eeeeec', black: '#2e3436', red: '#cc0000', green: '#4e9a06', yellow: '#c4a000', blue: '#3465a4', magenta: '#75507b', cyan: '#06989a', white: '#d3d7cf', brightBlack: '#555753', brightRed: '#ef2929', brightGreen: '#8ae234', brightYellow: '#fce94f', brightBlue: '#729fcf', brightMagenta: '#ad7fa8', brightCyan: '#34e2e2', brightWhite: '#eeeeec'}};" +
            "const fit = new FitAddon.FitAddon(); term.loadAddon(fit); term.open(document.getElementById('term'));" +
            "const fitNow = () => { try { fit.fit(); } catch (_) {} };" +
            "let ws = null, mode = 'idle', line = '', ctrlArmed = false;" +
            "const dot = document.querySelector('.title .dot'), host = document.querySelector('.title .host'), sub = document.querySelector('.title .sub');" +
            "const btnConnect = document.getElementById('btnConnect'), btnDisconnect = document.getElementById('btnDisconnect');" +
            "function setState(s) { dot.dataset.s = s; sub.textContent = '· ' + {idle:'not connected', connecting:'connecting…', connected:'connected', closed:'disconnected'}[s]; btnConnect.disabled = s === 'connecting' || s === 'connected'; btnDisconnect.disabled = s !== 'connecting' && s !== 'connected'; document.title = ({idle:'Terminal', connecting:'Connecting…', connected:'Connected', closed:'Disconnected'}[s]) + ' — remote-shell'; }" +
            "function connect() { if (ws) { try { ws.close(1000, 'replaced'); } catch (_) {} ws = null; } mode = 'connecting'; setState('connecting'); const sock = new WebSocket(WS_URL); sock.binaryType = 'arraybuffer'; ws = sock; sock.onopen = () => { if (ws !== sock) return; mode = 'connected'; setState('connected'); term.focus(); sock.send(JSON.stringify({type: 'auth', token: '{{TOKEN}}'})); sock.send(JSON.stringify({type: 'resize', rows: term.rows, cols: term.cols})); }; sock.onmessage = (e) => { if (ws !== sock) return; if (typeof e.data === 'string') term.write(e.data); else if (e.data instanceof ArrayBuffer) term.write(new Uint8Array(e.data)); else if (e.data instanceof Blob) { e.data.text().then(t => term.write(t)); } }; sock.onerror = () => { if (ws !== sock) return; term.write('\\r\\n\\x1b[31merror:\\x1b[0m connection error\\r\\n'); mode = 'closed'; setState('closed'); }; sock.onclose = (e) => { if (ws !== sock) return; ws = null; mode = 'closed'; setState('closed'); term.write('\\r\\nsession closed · code ' + e.code + '\\r\\npress Enter to reconnect\\r\\n'); }; }" +
            "function disconnect() { const s = ws; ws = null; if (s) { try { s.close(1000, 'user'); } catch (_) {} } mode = 'closed'; setState('closed'); }" +
            "function send(str) { if (ws && ws.readyState === WebSocket.OPEN) ws.send(new TextEncoder().encode(str)); }" +
            "function applyCtrl(data) { if (!ctrlArmed) return data; ctrlArmed = false; if (data.length === 1) { const c = data.charCodeAt(0); if (c >= 0x40 && c <= 0x7f) return String.fromCharCode(c & 0x1f); } return data; }" +
            "function handleInput(raw) { const data = applyCtrl(raw); if (mode === 'live') { term.write(data); if (ws && ws.readyState === WebSocket.OPEN) ws.send(new TextEncoder().encode(data)); else { term.write('\\r\\n\\x1b[31merror:\\x1b[0m socket not open — press Enter to reconnect\\r\\n'); mode = 'closed'; setState('closed'); } return; } if (mode === 'connecting') { if (data === '\\x03') disconnect('connection cancelled'); return; } if (mode === 'closed') { if (data.includes('\\r')) connect(); return; } if (data.length > 1 && data[0] === '\\x1b') return; for (const ch of data) { if (ch === '\\r' || ch === '\\n') { /* submit handled by connect, not needed here */ } else if (ch === '\\x7f' || ch === '\\b') { if (line.length) { line = line.slice(0, -1); term.write('\\b \\b'); } } else if (ch === '\\x03') { term.write('^C'); } else if (ch < ' ') { continue; } else { line += ch; term.write(ch); } } }" +
            "term.onData(handleInput);" +
            "term.attachCustomKeyEventHandler((ev) => { if (ev.type !== 'keydown') return true; if (ev.ctrlKey && ev.shiftKey && ev.code === 'KeyC') { const sel = term.getSelection(); if (sel && navigator.clipboard) navigator.clipboard.writeText(sel).catch(() => {}); ev.preventDefault(); return false; } if (ev.ctrlKey && ev.shiftKey && ev.code === 'KeyV') { ev.preventDefault(); if (navigator.clipboard) { navigator.clipboard.readText().then(t => { if (t) handleInput(t.replace(/\\r?\\n/g, '\\r')); }).catch(() => {}); } return false; } return true; });" +
            "document.getElementById('btnConnect').addEventListener('click', () => { connect(); term.focus(); });" +
            "document.getElementById('btnDisconnect').addEventListener('click', () => { disconnect(); });" +
            "document.getElementById('btnClear')?.addEventListener?.('click', () => { term.clear(); term.focus(); });" +
            "term.onResize(({rows, cols}) => { if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({type: 'resize', rows, cols})); });" +
            "new ResizeObserver(() => requestAnimationFrame(fitNow)).observe(document.getElementById('screen')); window.addEventListener('resize', () => requestAnimationFrame(fitNow));" +
            "document.getElementById('screen').addEventListener('click', () => term.focus()); document.addEventListener('click', () => term.focus()); window.addEventListener('focus', () => term.focus());" +
            "fitNow(); setState('idle'); term.write('\\x1b[1mTerminal\\x1b[0m — remote-shell\\r\\n'); term.write('\\x1b[2mConnect to ' + WS_URL + '\\r\\n'); term.focus();" +
            "</script></body></html>";

    // Command UI served at /cmd?token=... — runs a command via /cmd HTTP and shows exit code + output.
    private static final String CMD_PAGE =
            "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>Run command — remote-shell</title>" +
            "<link rel=\"preconnect\" href=\"https://fonts.gstatic.com\" crossorigin>" +
            "<link rel=\"stylesheet\" href=\"https://fonts.googleapis.com/css2?family=Ubuntu+Mono:wght@400;700&family=Ubuntu:wght@400;500;700&display=swap\">" +
            "<style>" +
            "* { box-sizing: border-box; } html, body { margin: 0; height: 100%; background: #300a24; color: #eeeeec; overflow: hidden; font-family: \"Ubuntu\", system-ui, sans-serif; display: flex; flex-direction: column; }" +
            "#headerbar { flex: 0 0 auto; height: 40px; display: grid; grid-template-columns: 1fr auto 1fr; align-items: center; padding: 0 8px; background: #3c3b37; border-bottom: 1px solid #242320; user-select: none; }" +
            ".hb-side { display: flex; align-items: center; gap: 6px; } .hb-side.right { justify-content: flex-end; }" +
            ".title { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 500; min-width: 0; max-width: 60vw; }" +
            ".title .host { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; } .title .sub { color: #b4b2aa; font-weight: 400; white-space: nowrap; }" +
            ".title .dot { width: 8px; height: 8px; border-radius: 50%; background: #b4b2aa; flex: 0 0 auto; }" +
            ".title .dot[data-s=\"connected\"] { background: #8ae234; }" +
            ".btn { font: 500 13px/1 \"Ubuntu\", system-ui, sans-serif; color: #eeeeec; background: transparent; border: 1px solid transparent; border-radius: 6px; padding: 7px 12px; cursor: pointer; } .btn:hover { background: #4d4c47; } .btn:disabled { color: #7c7b75; cursor: default; }" +
            ".btn.primary { background: #4e9a06; border-color: #3b7504; } .btn.primary:hover { background: #5cb008; } .btn.primary:disabled { background: #3c3b37; border-color: transparent; }" +
            "#screen { flex: 1; min-height: 0; padding: 12px; overflow: auto; }" +
            ".panel { background: #1a1a18; border: 1px solid #333; border-radius: 8px; padding: 12px; margin-bottom: 10px; }" +
            ".panel h2 { margin: 0 0 8px; font-size: 13px; color: #8ae234; } .panel p { margin: 0 0 10px; font-size: 12px; color: #b4b2aa; }" +
            ".panel input { width: 100%; padding: 6px 8px; margin-bottom: 6px; background: #0b0c0c; border: 1px solid #333; color: #eee; border-radius: 4px; font-family: inherit; font-size: 12px; box-sizing: border-box; }" +
            ".panel .row { display: flex; gap: 6px; margin-bottom: 6px; } .panel .btn { flex: 1; }" +
            ".panel .mono { font-family: \"Ubuntu Mono\", monospace; font-size: 11px; white-space: pre-wrap; }" +
            "#output { background: #0b0c0c; border: 1px solid #333; border-radius: 4px; padding: 10px; font-family: \"Ubuntu Mono\", monospace; font-size: 11px; white-space: pre-wrap; color: #8ae234; max-height: 60vh; overflow: auto; }" +
            ".err { color: #ef2929; } .ok { color: #8ae234; } .exit { color: #fce94f; margin-top: 6px; font-size: 11px; }" +
            "</style></head><body>" +
            "<header id=\"headerbar\">" +
            "<div class=\"hb-side\"><button class=\"btn primary\" id=\"btnBack\">Back</button><button class=\"btn\" id=\"btnClear\">Clear</button></div>" +
            "<div class=\"title\"><span class=\"dot\" id=\"dot\" data-s=\"connected\"></span><span class=\"host\" id=\"host\">Run command</span><span class=\"sub\" id=\"sub\">· remote-shell</span></div>" +
            "<div class=\"hb-side right\"></div>" +
            "</header>" +
            "<div id=\"screen\">" +
            "<div class=\"panel\">" +
            "<h2>Run command</h2>" +
            "<p>Token (already in URL): <span class=\"mono\" id=\"tok\">...</span></p>" +
            "<input type=\"text\" id=\"cmdInput\" placeholder=\"e.g. ls -la /sdcard\" />" +
            "<div class=\"row\"><button class=\"btn primary\" id=\"btnRun\">Run</button><button class=\"btn\" id=\"btnStop\">Stop</button></div>" +
            "</div>" +
            "<div id=\"output\"></div>" +
            "</div>" +
            "<script>" +
            "const qs = new URLSearchParams(location.search);" +
            "const token = qs.get('token') || '';" +
            "document.getElementById('tok').textContent = token;" +
            "const host = location.host;" +
            "const output = document.getElementById('output');" +
            "function log(html) { output.insertAdjacentHTML('beforeend', html + '\\n'); output.scrollTop = output.scrollHeight; }" +
            "function clearOut() { output.textContent = ''; }" +
            "async function run() {" +
            "  const cmd = document.getElementById('cmdInput').value.trim();" +
            "  if (!cmd) return;" +
            "  log('<span class=\"err\">> ' + escapeHtml(cmd) + '</span>');" +
            "  const url = 'http://' + host + '/cmd?cmd=' + encodeURIComponent(cmd);" +
            "  try {" +
            "    const resp = await fetch(url, {headers: {'Authorization': 'Bearer ' + token}});" +
            "    const text = await resp.text();" +
            "    const nl = text.indexOf('\\n');" +
            "    const code = nl >= 0 ? text.slice(0, nl) : '?';" +
            "    const body = nl >= 0 ? text.slice(nl + 1) : text;" +
            "    if (body) log(escapeHtml(body));" +
            "    log('<span class=\"exit\">exit code: ' + code + '</span>');" +
            "  } catch (e) {" +
            "    log('<span class=\"err\">error: ' + escapeHtml(String(e)) + '</span>');" +
            "  }" +
            "}" +
            "function escapeHtml(s) { return s.replace(/[&<>'\\\"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;',\"'\":\"&#39;','\\\"':'&quot;'}[c])); }" +
            "document.getElementById('btnRun').addEventListener('click', () => { run(); });" +
            "document.getElementById('cmdInput').addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); run(); } });" +
            "document.getElementById('btnClear').addEventListener('click', () => { clearOut(); });" +
            "document.getElementById('btnBack').addEventListener('click', () => { history.back(); });" +
            "document.getElementById('btnStop').addEventListener('click', () => { log('<span class=\"err\">stopped (server-side timeout applies)</span>'); });" +
            "</script></body></html>";

    private void serveCmdUi(OutputStream out) throws IOException {
        // /cmd UI is served without token (uses Bearer auth via JS)
        String page = CMD_PAGE;
        byte[] b = page.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void serveFile(OutputStream out, String name) throws IOException {
        name = NullSanitizer.strip(name);
        if (name == null || name.isEmpty()) {
            send(out, 400, "text/plain", "missing file name");
            return;
        }
        File f = new File(dir, name);
        boolean inside = f.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile());
        if (!inside || !isImage(f)) {
            send(out, 404, "text/plain", "not found");
            return;
        }
        byte[] data = Files.readAllBytes(f.toPath());
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + mime(f.getName()) +
                "\r\nContent-Length: " + data.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }

    private boolean isImage(File f) {
        return f.isFile() && NAME.matcher(f.getName()).matches()
                && IMAGE_EXT.contains(ext(f.getName()));
    }

    private static String ext(String name) {
        int d = name.lastIndexOf('.');
        return d < 0 ? "" : name.substring(d + 1).toLowerCase(Locale.ROOT);
    }

    private static String mime(String name) {
        switch (ext(name)) {
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            default: return "application/octet-stream";
        }
    }

    private static void send(OutputStream out, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            default: reason = "Error";
        }
        String head = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type +
                "\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    /** Copies all remaining bytes (InputStream.transferTo needs API 33). */
    private static void drain(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("line too long");
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static String queryParam(String query, String key) {
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && kv.substring(0, eq).equals(key)) {
                try {
                    return NullSanitizer.strip(URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
                } catch (Exception e) {
                    return NullSanitizer.strip(kv.substring(eq + 1));
                }
            }
        }
        return null;
    }

    // ---------- WebSocket ----------

    private void handshake(Map<String, String> headers, OutputStream out) throws IOException {
        String key = headers.get("sec-websocket-key");
        if (key == null) throw new IOException("missing Sec-WebSocket-Key");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            String accept = Base64.getEncoder().encodeToString(digest);
            String resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                    "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private void websocketSession(Socket s, InputStream in, OutputStream out) throws IOException {
        s.setSoTimeout(5_000);
        Frame first = readFrame(in);
        String given = NullSanitizer.strip(tokenFrom(first.text()));
        if (!authOk(given)) {
            writeFrame(out, 8, closePayload(1008));
            return;
        }
        s.setSoTimeout(0);

        // Controlling-terminal PTY shell inside rootfs if READY.
        boolean useRootfs = setupMgr.isSetupReadyAndCurrent(SetupConstants.ROOTFS_VERSION);
        final PtyHelper shell;
        try {
            shell = PtyHelper.start(dir.getAbsolutePath(), shellEnv(useRootfs));
        } catch (Throwable e) {
            // IOException, or UnsatisfiedLinkError if libmalorapty.so is missing.
            writeFrame(out, 8, closePayload(1011));
            return;
        }

        // Shell output -> WebSocket binary frames
        Thread pump = new Thread(() -> {
            try (InputStream pin = shell.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = pin.read(buf)) != -1) {
                    synchronized (out) {
                        writeFrame(out, 2, Arrays.copyOf(buf, n));
                    }
                }
            } catch (IOException ignored) {
            } finally {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        });
        pump.start();

        try {
            while (true) {
                Frame f = readFrame(in);
                if (f == null || f.opcode == 8) break;
                if (f.opcode == 9) {
                    synchronized (out) {
                        writeFrame(out, 10, f.payload);
                    }
                } else if (f.opcode == 2) {
                    // Keystrokes -> shell stdin
                    OutputStream stdin = shell.getOutputStream();
                    stdin.write(f.payload);
                    stdin.flush();
                } else if (f.opcode == 1) {
                    // Text frames after auth: handle {"type":"resize","rows":N,"cols":N}
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(new String(f.payload, StandardCharsets.UTF_8));
                        if ("resize".equals(o.optString("type"))) {
                            int rows = o.optInt("rows", 24);
                            int cols = o.optInt("cols", 80);
                            shell.setWinsize(rows, cols);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } finally {
            if (shell != null) shell.destroy();
            s.close();
        }
    }

    private static String tokenFrom(String text) {
        try {
            JSONObject o = new JSONObject(text);
            return "auth".equals(o.optString("type")) ? o.optString("token", null) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] closePayload(int code) {
        return new byte[]{(byte) (code >> 8), (byte) code};
    }

    static final class Frame {
        int opcode;
        byte[] payload;

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) return null;

        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) len = readN(in, 2);
        else if (len == 127) len = readN(in, 8);
        if (len > 1 << 20) throw new IOException("frame too large");

        byte[] mask = new byte[4];
        if (masked) readFully(in, mask);

        byte[] payload = new byte[(int) len];
        readFully(in, payload);
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }
        }

        Frame f = new Frame();
        f.opcode = opcode;
        f.payload = payload;
        return f;
    }

    private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) {
            out.write(len);
        } else if (len < 65536) {
            out.write(126);
            out.write(len >> 8);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) {
                out.write((int) (((long) len >>> (i * 8)) & 0xFF));
            }
        }
        out.write(payload);
        out.flush();
    }

    private static long readN(InputStream in, int n) throws IOException {
        long v = 0;
        for (int i = 0; i < n; i++) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            v = (v << 8) | b;
        }
        return v;
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
    }
}
