package com.tumuyan.ncnn.realsr;

import android.app.AlertDialog;
import android.content.Context;

public final class HighResWarningHelper {
    private HighResWarningHelper() {}

    public static void checkAndConfirm(
            Context context,
            int outWidth,
            int outHeight,
            long durationSec,
            boolean isVideo,
            Runnable onProceed
    ) {
        int maxDim = Math.max(outWidth, outHeight);
        boolean highRes = maxDim > 2560; // above 2K/QHD
        boolean ultra8k = maxDim >= 7000;
        boolean longVideo = isVideo && durationSec > 15L;
        boolean veryLongVideo = isVideo && durationSec > 30L;

        if (!highRes && !longVideo) {
            onProceed.run();
            return;
        }

        StringBuilder msg = new StringBuilder();
        if (veryLongVideo) {
            msg.append("• Durasi video ").append(durationSec).append(" detik (>30 dtk): pemrosesan akan memakan waktu sangat lama dan ruang cache sementara yang besar.\n");
        } else if (longVideo) {
            msg.append("• Durasi video ").append(durationSec).append(" detik (>15 dtk): suhu perangkat dapat meningkat selama proses.\n");
        }

        if (ultra8k) {
            msg.append("• Target resolusi mendekati/mencapai 8K (").append(outWidth).append("×").append(outHeight).append("): beban GPU/RAM sangat tinggi.\n");
        } else if (highRes) {
            msg.append("• Target resolusi tinggi (").append(outWidth).append("×").append(outHeight).append("): membutuhkan waktu dan memori ekstra.\n");
        }

        msg.append("\nAplikasi tidak membatasi resolusi atau durasi Anda. Disarankan memakai model ringan (skala 2x) jika perangkat terasa panas.");

        new AlertDialog.Builder(context)
                .setTitle("Peringatan Pemrosesan Berat")
                .setMessage(msg.toString())
                .setNegativeButton("Batal", null)
                .setPositiveButton("Tetap Lanjutkan", (dialog, which) -> onProceed.run())
                .show();
    }
}
