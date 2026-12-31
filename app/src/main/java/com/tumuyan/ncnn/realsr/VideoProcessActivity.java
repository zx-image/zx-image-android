package com.tumuyan.ncnn.realsr;

import android.content.Intent;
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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class VideoProcessActivity extends AppCompatActivity {
    private static final int REQ_PICK_VIDEO = 301;

    private TextView tvInfo;
    private TextView tvMeta;
    private TextView tvStatus;
    private ProgressBar progressBar;
    private Spinner spinnerScale;
    private Spinner spinnerModel;
    private Button btnStart;

    private Uri selectedVideoUri;
    private int srcWidth = 0;
    private int srcHeight = 0;
    private long durationSec = 0L;
    private volatile boolean isRunning = false;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final String[] scaleLabels = new String[]{"2x (Cepat)", "3x (Seimbang)", "4x (Tajam / Berat)"};
    private final int[] scaleValues = new int[]{2, 3, 4};
    private final String[] modelLabels = new String[]{
            "realsr-ncnn (models-DF2K)",
            "realcugan-ncnn (models-se)",
            "waifu2x-ncnn (models-cunet)",
            "srmd-ncnn (models-srmd)"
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
        Button btnPick = findViewById(R.id.btn_pick_video);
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
            durationSec = d != null ? (Long.parseLong(d) / 1000L) : 0L;
            tvInfo.setText("Video siap diproses (" + srcWidth + "×" + srcHeight + ")");
            tvMeta.setText("Durasi: " + durationSec + " detik · Tidak ada batas resolusi (peringatan otomatis jika >15 dtk / >2K).");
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
        progressBar.setProgress(0);

        final int modelIdx = spinnerModel.getSelectedItemPosition();
        final String modelBin = modelIdx == 0 ? "realsr-ncnn" : (modelIdx == 1 ? "realcugan-ncnn" : (modelIdx == 2 ? "waifu2x-ncnn" : "srmd-ncnn"));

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
                updateUi("Menyalin video ke cache lokal...", 5);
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
                File ffmpegFile = new File(nativeDir, "libffmpeg.so");
                if (!ffmpegFile.exists()) {
                    throw new Exception("Engine libffmpeg.so belum ditemukan di build ini (ABI arm64-v8a).");
                }

                updateUi("Mengekstrak audio & frame (FFmpeg)...", 15);
                runCmd(nativeDir, null, ffmpegFile.getAbsolutePath(), "-y", "-i", inputVideo.getAbsolutePath(), "-vn", "-acodec", "copy", audioFile.getAbsolutePath());

                CmdResult extractRes = runCmd(nativeDir, null, ffmpegFile.getAbsolutePath(), "-y", "-i", inputVideo.getAbsolutePath(), new File(inDir, "f_%05d.png").getAbsolutePath());
                File[] frames = inDir.listFiles((dir, name) -> name.endsWith(".png"));
                if (frames == null || frames.length == 0) {
                    String detail = extractRes.lastErrorLine.isEmpty() ? "exit=" + extractRes.exitCode : extractRes.lastErrorLine;
                    throw new Exception("Gagal mengekstrak frame: " + detail);
                }
                Arrays.sort(frames, Comparator.comparing(File::getName));

                File ncnnDir = new File(getFilesDir(), "realsr");
                File binFile = new File(ncnnDir, modelBin);
                if (!binFile.exists()) {
                    throw new Exception("Biner " + modelBin + " belum tersedia. Tambahkan folder assets/realsr dari rilis resmi RealSR-NCNN-Android ke app/src/main/assets/realsr/.");
                }

                for (int i = 0; i < frames.length; i++) {
                    if (!isRunning) throw new Exception("Dibatalkan");
                    File outFrame = new File(outDir, frames[i].getName());
                    CmdResult upRes = runCmd(nativeDir, ncnnDir, binFile.getAbsolutePath(), "-i", frames[i].getAbsolutePath(), "-o", outFrame.getAbsolutePath(), "-s", String.valueOf(scale));
                    if (upRes.exitCode != 0 && !outFrame.exists()) {
                        throw new Exception("Upscale gagal di frame " + (i + 1) + ": " + upRes.lastErrorLine);
                    }
                    int p = 20 + (int) (((i + 1) * 65f) / frames.length);
                    updateUi("Upscale frame " + (i + 1) + " / " + frames.length + " (" + modelBin + " " + scale + "x)", p);
                }

                updateUi("Menggabungkan ulang frame & audio ke MP4...", 90);
                CmdResult muxRes;
                if (audioFile.exists() && audioFile.length() > 100L) {
                    muxRes = runCmd(nativeDir, null, ffmpegFile.getAbsolutePath(), "-y", "-framerate", "30", "-i", new File(outDir, "f_%05d.png").getAbsolutePath(),
                            "-i", audioFile.getAbsolutePath(), "-c:v", "libx264", "-pix_fmt", "yuv420p", "-shortest", outputVideo.getAbsolutePath());
                } else {
                    muxRes = runCmd(nativeDir, null, ffmpegFile.getAbsolutePath(), "-y", "-framerate", "30", "-i", new File(outDir, "f_%05d.png").getAbsolutePath(),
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
                runOnUiThread(() -> btnStart.setText("Mulai Upscale Video"));
            }
        });
    }

    private static final class CmdResult {
        final int exitCode;
        final String lastErrorLine;

        CmdResult(int exitCode, String lastErrorLine) {
            this.exitCode = exitCode;
            this.lastErrorLine = lastErrorLine;
        }
    }

    private CmdResult runCmd(String nativeLibDir, File workDir, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        if (workDir != null && workDir.exists()) {
            pb.directory(workDir);
        }
        Map<String, String> env = pb.environment();
        String existingLd = env.get("LD_LIBRARY_PATH");
        String newLd = (existingLd != null && !existingLd.isEmpty())
                ? nativeLibDir + ":" + existingLd
                : nativeLibDir;
        env.put("LD_LIBRARY_PATH", newLd);

        Process p = pb.start();
        String lastLine = "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    lastLine = line.trim();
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
