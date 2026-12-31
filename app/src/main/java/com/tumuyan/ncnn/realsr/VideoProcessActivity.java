package com.tumuyan.ncnn.realsr;

import android.content.Intent;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class VideoProcessActivity extends AppCompatActivity {
    private static final int REQ_PICK_VIDEO = 301;

    private TextView tvInfo;
    private TextView tvMeta;
    private TextView tvStatus;
    private ProgressBar progressBar;
    private Spinner spinnerScale;
    private Spinner spinnerModel;
    private Button btnPick;
    private Button btnStart;

    private Uri selectedVideoUri;
    private int srcWidth = 0;
    private int srcHeight = 0;
    private long durationSec = 0L;
    private long srcDurationMs = 0L;
    private float srcFps = 0f;
    private volatile boolean isRunning = false;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final String[] scaleLabels = new String[]{"2x (Direkomendasikan)", "3x (Berat)", "4x (Sangat Berat)"};
    private final int[] scaleValues = new int[]{2, 3, 4};
    private final String[] modelLabels = new String[]{
            "realsr-ncnn (models-DF2K · Realistis)",
            "realcugan-ncnn (models-se · Cepat / Anime)"
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_video_process);

        tvInfo = findViewById(R.id.tv_video_info);
        tvMeta = findViewById(R.id.tv_video_meta);
        tvStatus = findViewById(R.id.tv_video_status);
        progressBar = findViewById(R.id.pb_video);
        spinnerScale = findViewById(R.id.spinner_video_scale);
        spinnerModel = findViewById(R.id.spinner_video_model);
        btnPick = findViewById(R.id.btn_pick_video);
        btnStart = findViewById(R.id.btn_start_video);

        spinnerScale.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, scaleLabels));
        spinnerModel.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modelLabels));

        btnPick.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("video/*");
            startActivityForResult(intent, REQ_PICK_VIDEO);
        });

        btnStart.setOnClickListener(v -> {
            if (isRunning) {
                isRunning = false;
                tvStatus.setText("Membatalkan proses...");
                return;
            }
            if (selectedVideoUri == null) {
                Toast.makeText(this, "Pilih video terlebih dahulu", Toast.LENGTH_SHORT).show();
                return;
            }
            int scale = scaleValues[spinnerScale.getSelectedItemPosition()];
            int outW = srcWidth * scale;
            int outH = srcHeight * scale;
            HighResWarningHelper.checkAndConfirm(this, outW, outH, durationSec, true, () -> startVideoPipeline(scale));
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_VIDEO && resultCode == RESULT_OK && data != null && data.getData() != null) {
            selectedVideoUri = data.getData();
            inspectVideo(selectedVideoUri);
        }
    }

    private void inspectVideo(Uri uri) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(this, uri);
            String w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            srcWidth = w != null ? Integer.parseInt(w) : 0;
            srcHeight = h != null ? Integer.parseInt(h) : 0;
            srcDurationMs = d != null ? Long.parseLong(d) : 0L;
            durationSec = srcDurationMs / 1000L;
            srcFps = detectVideoFps(uri);
            String fpsLabel = srcFps > 0f ? String.format(Locale.US, "%.2f FPS", srcFps) : "FPS otomatis";
            tvInfo.setText("Video siap diproses (" + srcWidth + "×" + srcHeight + ")");
            tvMeta.setText("Durasi: " + durationSec + " detik · " + fpsLabel + " · Resolusi asli: " + srcWidth + "×" + srcHeight);
        } catch (Exception e) {
            tvInfo.setText("Video dipilih (metadata gagal dibaca)");
            tvMeta.setText(e.getMessage());
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void startVideoPipeline(int scale) {
        isRunning = true;
        btnStart.setText("Batalkan Proses");
        setControlsEnabled(false);
        progressBar.setProgress(0);

        final int modelIdx = spinnerModel.getSelectedItemPosition();
        final String modelBin = modelIdx == 0 ? "realsr-ncnn" : "realcugan-ncnn";

        executor.execute(() -> {
            File workDir = new File(getCacheDir(), "zx_video_work");
            File inDir = new File(workDir, "in");
            File outDir = new File(workDir, "out");
            deleteRecursive(workDir);
            inDir.mkdirs();
            outDir.mkdirs();

            File inputVideo = new File(workDir, "input.mp4");
            File audioFile = new File(workDir, "audio.aac");
            File outMovies = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ZXImage");
            if (!outMovies.exists()) outMovies.mkdirs();
            File outputVideo = new File(outMovies, "zx_upscale_" + System.currentTimeMillis() + ".mp4");

            try {
                updateUi("Menyiapkan engine FFmpeg...", 3);
                try {
                    YoutubeDL.getInstance().init(getApplication());
                } catch (Exception ignored) {
                }
                FFmpeg.getInstance().init(getApplication());

                updateUi("Menyalin video ke cache lokal...", 6);
                try (InputStream is = getContentResolver().openInputStream(selectedVideoUri);
                     FileOutputStream fos = new FileOutputStream(inputVideo)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = is.read(buf)) > 0 && isRunning) {
                        fos.write(buf, 0, n);
                    }
                }
                if (!isRunning) throw new Exception("Dibatalkan");

                String nativeDir = getApplicationInfo().nativeLibraryDir;
                String ldPath = buildFfmpegLdLibraryPath(nativeDir);
                File ffmpegFile = resolveFfmpegBinary(nativeDir);
                if (ffmpegFile == null || !ffmpegFile.exists()) {
                    throw new Exception("Engine FFmpeg tidak ditemukan setelah inisialisasi.");
                }

                updateUi("Mengekstrak audio & frame (FFmpeg)...", 15);
                runCmd(ldPath, null, ffmpegFile.getAbsolutePath(), "-y", "-i", inputVideo.getAbsolutePath(), "-vn", "-acodec", "copy", audioFile.getAbsolutePath());

                CmdResult extractRes = runCmdWithProgress(ldPath, null, line -> {
                    if (line.contains("frame=")) {
                        updateUi("Mengekstrak frame (FFmpeg): " + line.substring(line.indexOf("frame=")).split("\\s+q=")[0].trim(), 15);
                    }
                }, ffmpegFile.getAbsolutePath(), "-y", "-i", inputVideo.getAbsolutePath(), "-compression_level", "1", new File(inDir, "f_%05d.png").getAbsolutePath());
                File[] frames = inDir.listFiles((dir, name) -> name.endsWith(".png"));
                if (frames == null || frames.length == 0) {
                    String detail = extractRes.lastErrorLine.isEmpty() ? "exit=" + extractRes.exitCode : extractRes.lastErrorLine;
                    throw new Exception("Gagal mengekstrak frame: " + detail);
                }
                Arrays.sort(frames, Comparator.comparing(File::getName));

                File ncnnDir = new File(getCacheDir(), "realsr");
                File binFile = new File(ncnnDir, modelBin);
                if (!binFile.exists()) {
                    updateUi("Menyiapkan biner & model " + modelBin + "...", 18);
                    AssetsCopyer.releaseAssets(this, "realsr", getCacheDir().getAbsolutePath(), true);
                }
                if (!binFile.exists()) {
                    ncnnDir = new File(getFilesDir(), "realsr");
                    binFile = new File(ncnnDir, modelBin);
                }
                if (!binFile.exists()) {
                    throw new Exception("Biner " + modelBin + " belum tersedia di cache/realsr.");
                }
                if (!binFile.canExecute()) {
                    binFile.setExecutable(true, false);
                }

                final long upscaleStartMs = System.currentTimeMillis();
                final int totalFrames = frames.length;
                final AtomicBoolean pollingActive = new AtomicBoolean(true);
                final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
                updateUi("[Folder] Menyiapkan " + modelBin + " (" + totalFrames + " frame, " + scale + "x)...", 22);

                poller.scheduleAtFixedRate(() -> {
                    if (!pollingActive.get() || !isRunning) return;
                    int count = countValidPngs(outDir);
                    int p = 22 + (int) ((count * 63f) / totalFrames);
                    if (count > 0) {
                        double elapsedSec = Math.max(0.5, (System.currentTimeMillis() - upscaleStartMs) / 1000.0);
                        double secPerFrame = elapsedSec / count;
                        long etaSec = Math.max(0L, Math.round(secPerFrame * (totalFrames - count)));
                        String msg = String.format(Locale.US,
                                "[Folder] Frame %d / %d · ~%.1f dtk/frame · Sisa ~%s (%s %dx)",
                                count, totalFrames, secPerFrame, formatEta(etaSec), modelBin, scale);
                        updateUi(msg, p);
                    } else {
                        long waitSec = Math.max(0L, (System.currentTimeMillis() - upscaleStartMs) / 1000L);
                        updateUi("[Folder] Memproses frame pertama... (" + waitSec + " dtk · " + modelBin + " " + scale + "x)", 22);
                    }
                }, 1, 1, TimeUnit.SECONDS);

                CmdResult batchRes;
                try {
                    batchRes = runCmd(ncnnDir.getAbsolutePath(), ncnnDir, binFile.getAbsolutePath(),
                            "-i", inDir.getAbsolutePath(), "-o", outDir.getAbsolutePath(), "-s", String.valueOf(scale));
                } finally {
                    pollingActive.set(false);
                    poller.shutdownNow();
                }

                boolean batchOk = batchRes.exitCode == 0;
                if (batchOk) {
                    for (File f : frames) {
                        File outFrame = new File(outDir, f.getName());
                        if (!outFrame.exists() || outFrame.length() < 1024L) {
                            batchOk = false;
                            break;
                        }
                    }
                }

                if (!batchOk) {
                    long fallbackStartMs = System.currentTimeMillis();
                    int fallbackDone = 0;
                    for (int i = 0; i < totalFrames; i++) {
                        if (!isRunning) throw new Exception("Dibatalkan");
                        File outFrame = new File(outDir, frames[i].getName());
                        if (outFrame.exists() && outFrame.length() >= 1024L) {
                            continue;
                        }
                        CmdResult upRes = runCmd(ncnnDir.getAbsolutePath(), ncnnDir, binFile.getAbsolutePath(),
                                "-i", frames[i].getAbsolutePath(), "-o", outFrame.getAbsolutePath(), "-s", String.valueOf(scale));
                        if (upRes.exitCode != 0 || !outFrame.exists() || outFrame.length() < 1024L) {
                            String detail = upRes.lastErrorLine.isEmpty()
                                    ? "output kosong/rusak (" + outFrame.length() + " B)"
                                    : upRes.lastErrorLine;
                            throw new Exception("[Fallback] Upscale gagal di frame " + (i + 1) + ": " + detail);
                        }
                        fallbackDone++;
                        int currentDone = countValidPngs(outDir);
                        double elapsedSec = Math.max(0.5, (System.currentTimeMillis() - fallbackStartMs) / 1000.0);
                        double secPerFrame = elapsedSec / fallbackDone;
                        long etaSec = Math.max(0L, Math.round(secPerFrame * Math.max(0, totalFrames - currentDone)));
                        int p = 22 + (int) ((currentDone * 63f) / totalFrames);
                        String msg = String.format(Locale.US,
                                "[Fallback] Frame %d / %d · ~%.1f dtk/frame · Sisa ~%s (%s %dx)",
                                currentDone, totalFrames, secPerFrame, formatEta(etaSec), modelBin, scale);
                        updateUi(msg, p);
                    }
                }

                float targetFps = srcFps;
                if (targetFps <= 0f && srcDurationMs > 0L) {
                    targetFps = (frames.length * 1000f) / srcDurationMs;
                }
                if (targetFps < 1f || targetFps > 120f) {
                    targetFps = 30f;
                }
                String fpsArg = String.format(Locale.US, "%.3f", targetFps);

                updateUi("Menggabungkan ulang frame & audio ke MP4 (" + String.format(Locale.US, "%.2f", targetFps) + " FPS)...", 90);
                CmdResult muxRes;
                if (audioFile.exists() && audioFile.length() > 100L) {
                    muxRes = runCmd(ldPath, null, ffmpegFile.getAbsolutePath(), "-y", "-framerate", fpsArg, "-i", new File(outDir, "f_%05d.png").getAbsolutePath(),
                            "-i", audioFile.getAbsolutePath(), "-c:v", "libx264", "-pix_fmt", "yuv420p", "-shortest", outputVideo.getAbsolutePath());
                } else {
                    muxRes = runCmd(ldPath, null, ffmpegFile.getAbsolutePath(), "-y", "-framerate", fpsArg, "-i", new File(outDir, "f_%05d.png").getAbsolutePath(),
                            "-c:v", "libx264", "-pix_fmt", "yuv420p", outputVideo.getAbsolutePath());
                }
                if (muxRes.exitCode != 0 || !outputVideo.exists()) {
                    throw new Exception("Gagal menggabungkan video: " + muxRes.lastErrorLine);
                }

                MediaScannerConnection.scanFile(this, new String[]{outputVideo.getAbsolutePath()}, null, null);
                updateUi("Selesai tersimpan di Movies/ZXImage/" + outputVideo.getName(), 100);
            } catch (Exception e) {
                updateUi("Status: " + e.getMessage(), 0);
            } finally {
                deleteRecursive(workDir);
                isRunning = false;
                runOnUiThread(() -> {
                    btnStart.setText("Mulai Upscale Video");
                    setControlsEnabled(true);
                });
            }
        });
    }

    private void setControlsEnabled(boolean enabled) {
        if (spinnerScale != null) spinnerScale.setEnabled(enabled);
        if (spinnerModel != null) spinnerModel.setEnabled(enabled);
        if (btnPick != null) btnPick.setEnabled(enabled);
    }

    private int countValidPngs(File dir) {
        File[] list = dir.listFiles((d, name) -> name.endsWith(".png") && new File(d, name).length() >= 1024L);
        return list != null ? list.length : 0;
    }

    private String formatEta(long totalSec) {
        if (totalSec < 60L) {
            return totalSec + " dtk";
        }
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        if (mins < 60L) {
            return mins + "m " + secs + "d";
        }
        long hours = mins / 60L;
        long remMins = mins % 60L;
        return hours + "j " + remMins + "m";
    }

    private float detectVideoFps(Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(this, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        int fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                        if (fps >= 1 && fps <= 120) return (float) fps;
                    }
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                extractor.release();
            } catch (Exception ignored) {
            }
        }
        return 0f;
    }

    private File resolveFfmpegBinary(String nativeDir) {
        File pkgBin = new File(getNoBackupFilesDir(), "youtubedl-android/packages/ffmpeg/usr/bin/ffmpeg");
        if (pkgBin.exists()) return pkgBin;
        File nativeBin = new File(nativeDir, "libffmpeg.so");
        if (nativeBin.exists()) return nativeBin;
        return null;
    }

    private String buildFfmpegLdLibraryPath(String nativeDir) {
        List<String> dirs = new ArrayList<>();
        File ffmpegUsrLib = new File(getNoBackupFilesDir(), "youtubedl-android/packages/ffmpeg/usr/lib");
        if (ffmpegUsrLib.exists()) dirs.add(ffmpegUsrLib.getAbsolutePath());

        File pythonUsrLib = new File(getNoBackupFilesDir(), "youtubedl-android/packages/python/usr/lib");
        if (pythonUsrLib.exists()) dirs.add(pythonUsrLib.getAbsolutePath());

        // Fallback scan for any directory containing libavdevice.so*
        findDirContainingPrefix(getNoBackupFilesDir(), "libavdevice.so", dirs, 0);
        if (nativeDir != null && !nativeDir.isEmpty()) dirs.add(nativeDir);

        StringBuilder sb = new StringBuilder();
        for (String d : dirs) {
            if (sb.length() > 0) sb.append(":");
            sb.append(d);
        }
        return sb.toString();
    }

    private void findDirContainingPrefix(File dir, String prefix, List<String> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 6) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isFile() && c.getName().startsWith(prefix)) {
                String path = dir.getAbsolutePath();
                if (!out.contains(path)) out.add(path);
                return;
            } else if (c.isDirectory()) {
                findDirContainingPrefix(c, prefix, out, depth + 1);
            }
        }
    }

    private static final class CmdResult {
        final int exitCode;
        final String lastErrorLine;

        CmdResult(int exitCode, String lastErrorLine) {
            this.exitCode = exitCode;
            this.lastErrorLine = lastErrorLine;
        }
    }

    private interface LineCallback {
        void onLine(String line);
    }

    private CmdResult runCmd(String ldLibraryPath, File workDir, String... cmd) throws Exception {
        return runCmdWithProgress(ldLibraryPath, workDir, null, cmd);
    }

    private CmdResult runCmdWithProgress(String ldLibraryPath, File workDir, LineCallback callback, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        if (workDir != null && workDir.exists()) {
            pb.directory(workDir);
        }
        Map<String, String> env = pb.environment();
        if (ldLibraryPath != null && !ldLibraryPath.isEmpty()) {
            env.put("LD_LIBRARY_PATH", ldLibraryPath);
        }

        Process p = pb.start();
        String lastLine = "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    lastLine = trimmed;
                    if (callback != null) {
                        callback.onLine(trimmed);
                    }
                }
                if (!isRunning) {
                    p.destroy();
                    throw new Exception("Dibatalkan");
                }
            }
        }
        int code = p.waitFor();
        return new CmdResult(code, lastLine);
    }

    private void updateUi(String text, int progress) {
        runOnUiThread(() -> {
            tvStatus.setText(text);
            progressBar.setProgress(progress);
        });
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
