package com.example.rt;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;

/**
 * Setup screen shown on first launch (or when setup is invalid).
 * Downloads and extracts the remote rootfs, then verifies it through proot.
 */
public class SetupActivity extends Activity {

    private SetupManager setupMgr;
    private DownloadTask downloadTask;
    private boolean cancelled;

    private TextView statusText;
    private TextView infoText;
    private ProgressBar progressBar;
    private Button retryButton;
    private Button startButton;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupMgr = new SetupManager(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 80, 40, 40);
        root.setBackgroundColor(0xFF111111);

        statusText = new TextView(this);
        statusText.setTextSize(20);
        statusText.setTextColor(0xFFEEEEEE);

        infoText = new TextView(this);
        infoText.setTextSize(14);
        infoText.setTextColor(0xFFBBBBBB);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);

        retryButton = new Button(this);
        retryButton.setText("Retry");
        retryButton.setOnClickListener(v -> retry());

        startButton = new Button(this);
        startButton.setText("Open Terminal");
        startButton.setOnClickListener(v -> {
            ShellService.start(this);
            finish();
        });

        root.addView(statusText);
        root.addView(infoText);
        root.addView(progressBar);
        root.addView(retryButton);
        root.addView(startButton);

        setContentView(root);

        // Initial state
        updateUi();

        // Start setup if needed
        if (!setupMgr.isSetupReadyAndCurrent(SetupConstants.ROOTFS_VERSION)) {
            startSetup();
        }
    }

    @Override
    protected void onDestroy() {
        cancelled = true;
        if (downloadTask != null) {
            downloadTask.cancel();
        }
        super.onDestroy();
    }

    private void startSetup() {
        if (!setupMgr.hasEnoughStorage()) {
            setStatus("Error", "Less than 1.5 GB free storage. Cannot start setup.");
            retryButton.setVisibility(View.VISIBLE);
            startButton.setVisibility(View.GONE);
            progressBar.setVisibility(View.GONE);
            return;
        }

        setStatus("Downloading", "Downloading rootfs tarball...");
        retryButton.setVisibility(View.GONE);
        startButton.setVisibility(View.GONE);
        progressBar.setVisibility(View.VISIBLE);

        cancelled = false;
        downloadTask = new DownloadTask(
                this,
                SetupConstants.ROOTFS_URL,
                SetupConstants.ROOTFS_SHA256,
                setupMgr.getTarballFile(),
                setupMgr.getTarballTmpFile(),
                new DownloadTask.Listener() {
                    @Override
                    public void onProgress(long downloaded, long total, int percent) {
                        mainHandler.post(() -> {
                            progressBar.setProgress(percent);
                            setStatus("Downloading",
                                    formatBytes(downloaded) + " / " + formatBytes(total)
                                            + " (" + percent + "%)");
                        });
                    }

                    @Override
                    public void onStage(String stage) {
                        mainHandler.post(() -> setStatus(stage, stage));
                    }

                    @Override
                    public void onSuccess(File tarball) {
                        mainHandler.post(() -> extractTarball(tarball));
                    }

                    @Override
                    public void onFailure(String message) {
                        mainHandler.post(() -> {
                            setupMgr.writeState(SetupState.FAILED, null);
                            setStatus("Failed", message);
                            retryButton.setVisibility(View.VISIBLE);
                            startButton.setVisibility(View.GONE);
                            progressBar.setVisibility(View.GONE);
                        });
                    }
                });

        new Thread(() -> {
            try {
                downloadTask.run();
            } catch (IOException e) {
                mainHandler.post(() -> {
                    setupMgr.writeState(SetupState.FAILED, null);
                    setStatus("Failed", "Download error: " + e.getMessage());
                    retryButton.setVisibility(View.VISIBLE);
                    startButton.setVisibility(View.GONE);
                    progressBar.setVisibility(View.GONE);
                });
            }
        }).start();
    }

    private void extractTarball(File tarball) {
        setStatus("Extracting", "Extracting rootfs...");
        progressBar.setProgress(0);

        new Thread(() -> {
            try {
                setupMgr.writeState(SetupState.EXTRACTING, null);
                // Clear leftovers from a failed attempt; otherwise extraction collides
                // with existing entries (e.g. symlinks already present).
                recursiveDelete(setupMgr.getRootfsTmpDir());
                setupMgr.getRootfsTmpDir().mkdirs();

                TarExtractor.extract(tarball, setupMgr.getRootfsTmpDir(),
                        (bytesRead, totalSize) -> {
                            int percent = totalSize > 0
                                    ? (int) ((bytesRead * 100L) / totalSize) : 0;
                            mainHandler.post(() -> progressBar.setProgress(percent));
                        });

                // Rename tmp -> rootfs (remove any existing rootfs first)
                recursiveDelete(setupMgr.getRootfsDir());
                if (!setupMgr.getRootfsTmpDir().renameTo(setupMgr.getRootfsDir())) {
                    throw new IOException("Failed to rename rootfs.tmp to rootfs");
                }

                // Verify through proot
                verifyRootfs();
            } catch (Exception e) {
                mainHandler.post(() -> {
                    setupMgr.writeState(SetupState.FAILED, null);
                    setStatus("Failed", "Extraction error: " + e.getMessage());
                    retryButton.setVisibility(View.VISIBLE);
                    startButton.setVisibility(View.GONE);
                    progressBar.setVisibility(View.GONE);
                });
            }
        }).start();
    }

    private void verifyRootfs() {
        mainHandler.post(() -> setStatus("Verifying", "Verifying rootfs through proot..."));
        File proot = new File(setupMgr.getFilesDir().getParent(),
                "lib/arm64-v8a/libproot.so");
        if (!proot.exists()) {
            // Also try nativeLibraryDir
            proot = null;
            android.content.pm.ApplicationInfo ai = getApplicationInfo();
            File nd = new File(ai.nativeLibraryDir);
            if (nd.exists()) {
                File[] libs = nd.listFiles();
                if (libs != null) {
                    for (File f : libs) {
                        if (f.getName().equals("libproot.so") && f.canExecute()) {
                            proot = f;
                            break;
                        }
                    }
                }
            }
        }

        final boolean[] ok = {false};
        ok[0] = ProbeRunner.runProbe(setupMgr.getRootfsDir(), proot);

        mainHandler.post(() -> {
            if (ok[0]) {
                setupMgr.writeState(SetupState.READY, SetupConstants.ROOTFS_VERSION);
                setStatus("Ready", "Rootfs ready. Open terminal to use.");
                retryButton.setVisibility(View.GONE);
                startButton.setVisibility(View.VISIBLE);
                progressBar.setVisibility(View.GONE);
            } else {
                setupMgr.writeState(SetupState.FAILED, null);
                setStatus("Failed", "Proot probe failed. Rootfs may be incomplete.");
                retryButton.setVisibility(View.VISIBLE);
                startButton.setVisibility(View.GONE);
                progressBar.setVisibility(View.GONE);
            }
        });
    }

    private void retry() {
        // Reset to tarball download state; keep any partial tarball for resume
        setStatus("Downloading", "Resuming download...");
        retryButton.setVisibility(View.GONE);
        startButton.setVisibility(View.GONE);
        progressBar.setVisibility(View.VISIBLE);
        cancelled = false;
        downloadTask = new DownloadTask(
                this,
                SetupConstants.ROOTFS_URL,
                SetupConstants.ROOTFS_SHA256,
                setupMgr.getTarballFile(),
                setupMgr.getTarballTmpFile(),
                new DownloadTask.Listener() {
                    @Override
                    public void onProgress(long downloaded, long total, int percent) {
                        mainHandler.post(() -> {
                            progressBar.setProgress(percent);
                            setStatus("Downloading",
                                    formatBytes(downloaded) + " / " + formatBytes(total)
                                            + " (" + percent + "%)");
                        });
                    }

                    @Override
                    public void onStage(String stage) {
                        mainHandler.post(() -> setStatus(stage, stage));
                    }

                    @Override
                    public void onSuccess(File tarball) {
                        mainHandler.post(() -> extractTarball(tarball));
                    }

                    @Override
                    public void onFailure(String message) {
                        mainHandler.post(() -> {
                            setupMgr.writeState(SetupState.FAILED, null);
                            setStatus("Failed", message);
                            retryButton.setVisibility(View.VISIBLE);
                            startButton.setVisibility(View.GONE);
                            progressBar.setVisibility(View.GONE);
                        });
                    }
                });
        new Thread(() -> {
            try {
                downloadTask.run();
            } catch (IOException e) {
                mainHandler.post(() -> {
                    setupMgr.writeState(SetupState.FAILED, null);
                    setStatus("Failed", "Download error: " + e.getMessage());
                    retryButton.setVisibility(View.VISIBLE);
                    startButton.setVisibility(View.GONE);
                    progressBar.setVisibility(View.GONE);
                });
            }
        }).start();
    }

    private void setStatus(String stage, String message) {
        statusText.setText(stage);
        infoText.setText(message);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double val = bytes / Math.pow(1024, exp);
        return String.format("%.1f %s", val, units[exp]);
    }

    /** Recursively delete a directory tree. */
    private static void recursiveDelete(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    recursiveDelete(child);
                }
            }
        }
        f.delete();
    }

    private void updateUi() {
        SetupState state = setupMgr.readState();
        String version = setupMgr.readVersion();
        if (setupMgr.isSetupReadyAndCurrent(SetupConstants.ROOTFS_VERSION)) {
            setStatus("Ready", "Rootfs v" + version + " is ready.");
            retryButton.setVisibility(View.GONE);
            startButton.setVisibility(View.VISIBLE);
            progressBar.setVisibility(View.GONE);
        } else if (state == SetupState.FAILED) {
            setStatus("Failed", "Setup failed. Tap Retry to restart.");
            retryButton.setVisibility(View.VISIBLE);
            startButton.setVisibility(View.GONE);
            progressBar.setVisibility(View.GONE);
        } else {
            setStatus("Starting", "Initializing setup...");
            retryButton.setVisibility(View.GONE);
            startButton.setVisibility(View.GONE);
            progressBar.setVisibility(View.VISIBLE);
        }
    }
}
