package ru.miacomsoft.nikon;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Locale;

/** Live view, still capture and movie recording over PTP. */
public final class CapturePanel extends JPanel {
    private final AppFrame app;
    private final JLabel previewLabel = new JLabel("Предпросмотр не запущен",
            SwingConstants.CENTER);
    private final JLabel statusLabel = new JLabel("Не подключено");
    private final JLabel hintLabel = new JLabel(" ");
    private final JLabel recordingLabel = new JLabel(" ");
    private final JButton previewButton = new JButton("Предпросмотр");
    private final JButton photoButton = new JButton("Фото");
    private final JButton videoButton = new JButton("Видео");
    private final Timer recordingTimer;

    private volatile boolean previewActive;
    private volatile boolean previewBusy;
    private volatile boolean visible;
    private volatile boolean operationBusy;
    private volatile boolean videoStarting;
    private volatile boolean recording;
    private volatile long recordingStartedAt;
    private volatile int previewGeneration;
    private Thread previewThread;
    private BufferedImage lastImage;

    public CapturePanel(AppFrame app) {
        this.app = app;
        setLayout(new BorderLayout(6, 6));
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        previewLabel.setOpaque(true);
        previewLabel.setBackground(Color.BLACK);
        previewLabel.setForeground(Color.LIGHT_GRAY);
        previewLabel.setPreferredSize(new Dimension(800, 450));
        previewLabel.setFont(previewLabel.getFont().deriveFont(18f));

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 4));
        controls.add(previewButton);
        controls.add(photoButton);
        controls.add(videoButton);
        controls.add(recordingLabel);

        JPanel bottom = new JPanel(new BorderLayout(4, 4));
        bottom.add(statusLabel, BorderLayout.NORTH);
        bottom.add(hintLabel, BorderLayout.SOUTH);

        add(previewLabel, BorderLayout.CENTER);
        add(controls, BorderLayout.SOUTH);
        add(bottom, BorderLayout.SOUTH);
        // Put controls above the status line.
        JPanel south = new JPanel(new BorderLayout());
        south.add(controls, BorderLayout.NORTH);
        south.add(bottom, BorderLayout.CENTER);
        remove(controls);
        remove(bottom);
        add(south, BorderLayout.SOUTH);

        recordingTimer = new Timer(500, e -> updateRecordingLabel());
        recordingTimer.setRepeats(true);

        previewButton.addActionListener(e -> togglePreview());
        photoButton.addActionListener(e -> takePhoto());
        videoButton.addActionListener(e -> toggleVideo());
        previewLabel.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                showImage(lastImage);
            }
        });
        updateUi();
    }

    public boolean isRecording() {
        return recording || videoStarting;
    }

    public void onConnected() {
        statusLabel.setText("PTP подключён");
        if (visible) {
            startPreview();
        }
        updateUi();
    }

    public void onDisconnected() {
        stopPreviewPolling();
        stopRecordingTimer();
        previewActive = false;
        previewBusy = false;
        visible = false;
        operationBusy = false;
        videoStarting = false;
        recording = false;
        recordingStartedAt = 0;
        previewLabel.setIcon(null);
        previewLabel.setText("Предпросмотр не запущен");
        lastImage = null;
        recordingLabel.setText(" ");
        statusLabel.setText("Не подключено");
        hintLabel.setText(" ");
        updateUi();
    }

    public void onShown() {
        visible = true;
        if (app.isConnected()) {
            startPreview();
        } else {
            statusLabel.setText("PTP не подключён");
        }
        updateUi();
    }

    public void onHidden() {
        if (!visible) return;
        visible = false;
        final boolean wasRecording = recording || videoStarting;
        final int elapsed = recording
                ? (int) Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 100) : 0;
        stopPreviewPolling();
        stopRecordingTimer();
        previewActive = false;
        previewBusy = false;
        previewGeneration++;
        recording = false;
        videoStarting = false;
        recordingStartedAt = 0;
        operationBusy = false;
        recordingLabel.setText(" ");
        if (app.isConnected()) {
            PtpClient session = app.getSession();
            app.getExecutor().execute(() -> {
                if (wasRecording) {
                    try {
                        session.stopMovieRecording(elapsed);
                    } catch (Throwable t) {
                        app.log("stop movie on leave: " + t);
                    }
                }
                try {
                    session.stopLiveView();
                } catch (Throwable t) {
                    app.log("stop live view on leave: " + t);
                }
                try {
                    session.setHostMode(0);
                } catch (Throwable t) {
                    app.log("restore camera mode on leave: " + t);
                }
            });
        }
        previewLabel.setIcon(null);
        previewLabel.setText("Предпросмотр не запущен");
        lastImage = null;
        statusLabel.setText("Съёмка остановлена");
        updateUi();
    }

    private void updateUi() {
        boolean connected = app.isConnected();
        previewButton.setEnabled(connected && !previewBusy);
        previewButton.setText(previewBusy ? "…" : (previewActive ? "Стоп" : "Предпросмотр"));
        photoButton.setEnabled(connected && !operationBusy && !videoStarting);
        videoButton.setEnabled(connected && !operationBusy);
        videoButton.setText(recording || videoStarting ? "Стоп" : "Видео");
    }

    private void togglePreview() {
        if (previewBusy) return;
        if (previewActive) {
            stopPreview(false);
        } else {
            startPreview();
        }
    }

    private void startPreview() {
        if (previewBusy || previewActive) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        previewBusy = true;
        final int generation = ++previewGeneration;
        updateUi();
        statusLabel.setText("Запуск предпросмотра…");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            Throwable modeError = null;
            try {
                session.setHostMode(1);
            } catch (Throwable t) {
                modeError = t;
            }
            if (!visible || generation != previewGeneration) return;
            try {
                session.startLiveView();
            } catch (Throwable t) {
                final Throwable failure = t;
                final Throwable modeFailure = modeError;
                SwingUtilities.invokeLater(() -> {
                    previewBusy = false;
                    previewActive = false;
                    updateUi();
                    if (visible) {
                        statusLabel.setText("Предпросмотр недоступен: "
                                + PtpErrors.friendly(failure));
                    }
                    if (modeFailure != null) {
                        app.log("ChangeCameraMode(1): " + modeFailure);
                    }
                });
                return;
            }
            if (!visible || generation != previewGeneration) {
                try {
                    session.stopLiveView();
                } catch (Throwable ignored) {
                }
                return;
            }
            final Throwable modeFailure = modeError;
            SwingUtilities.invokeLater(() -> {
                if (!visible || generation != previewGeneration) return;
                previewBusy = false;
                previewActive = true;
                updateUi();
                startPreviewPolling(generation);
                statusLabel.setText("Предпросмотр запущен");
                if (modeFailure != null) app.log("ChangeCameraMode(1): " + modeFailure);
            });
        });
    }

    private void startPreviewPolling(int generation) {
        Thread thread = new Thread(() -> {
            while (previewActive && generation == previewGeneration && app.isConnected()) {
                try {
                    byte[] jpeg = app.getSession().getLiveViewJpeg();
                    BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
                    if (image != null && generation == previewGeneration && previewActive) {
                        SwingUtilities.invokeLater(() -> {
                            if (generation == previewGeneration && previewActive) {
                                lastImage = image;
                                showImage(image);
                            }
                        });
                    }
                    Thread.sleep(35);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable t) {
                    app.log("live view: " + t);
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, "camera-live-view");
        thread.setDaemon(true);
        previewThread = thread;
        thread.start();
    }

    private void stopPreviewPolling() {
        previewGeneration++;
        previewActive = false;
        Thread thread = previewThread;
        previewThread = null;
        if (thread != null) thread.interrupt();
    }

    private void stopPreview(boolean restoreHostMode) {
        if (previewBusy) return;
        previewBusy = true;
        stopPreviewPolling();
        previewActive = false;
        updateUi();
        statusLabel.setText("Остановка предпросмотра…");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            try {
                if (session != null) session.stopLiveView();
            } catch (Throwable t) {
                app.log("stop live view: " + t);
            }
            if (restoreHostMode) {
                try {
                    if (session != null) session.setHostMode(0);
                } catch (Throwable t) {
                    app.log("restore camera mode: " + t);
                }
            }
            SwingUtilities.invokeLater(() -> {
                previewBusy = false;
                updateUi();
                if (visible) statusLabel.setText("Предпросмотр остановлен");
            });
        });
        previewLabel.setIcon(null);
        previewLabel.setText("Предпросмотр остановлен");
        lastImage = null;
    }

    private void takePhoto() {
        if (operationBusy || videoStarting) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        operationBusy = true;
        final boolean resumePreview = previewActive;
        if (resumePreview) {
            stopPreviewPolling();
        }
        final int generation = previewGeneration;
        updateUi();
        statusLabel.setText("Фото: съёмка…");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            Throwable captureError = null;
            try {
                session.captureStill();
            } catch (Throwable t) {
                captureError = t;
            }
            boolean previewRestarted = false;
            if (resumePreview && visible && generation == previewGeneration) {
                try {
                    session.stopLiveView();
                } catch (Throwable t) {
                    app.log("stop live view after photo: " + t);
                }
                for (int attempt = 0; attempt < 5 && visible && generation == previewGeneration;
                     attempt++) {
                    try {
                        Thread.sleep(attempt == 0 ? 250 : 400);
                        session.startLiveView();
                        previewRestarted = true;
                        break;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Throwable t) {
                        app.log("restart live view after photo: " + t);
                    }
                }
            }
            final Throwable error = captureError;
            final boolean restarted = previewRestarted;
            SwingUtilities.invokeLater(() -> {
                operationBusy = false;
                if (!visible) {
                    updateUi();
                    return;
                }
                if (resumePreview && restarted && generation == previewGeneration) {
                    previewActive = true;
                    startPreviewPolling(previewGeneration);
                }
                updateUi();
                if (error == null) {
                    statusLabel.setText(restarted ? "Фото сделано; предпросмотр восстановлен"
                            : "Фото сделано");
                    hintLabel.setText("Файл появится в списке; откройте «Файлы» или «Обновить».");
                    app.onPhotoTaken();
                } else {
                    statusLabel.setText("Ошибка фото: " + PtpErrors.friendly(error));
                }
            });
        });
    }

    private void toggleVideo() {
        if (operationBusy) return;
        if (!app.isConnected()) {
            statusLabel.setText("PTP не подключён");
            return;
        }
        final boolean stopping = recording || videoStarting;
        final int elapsed = recording
                ? (int) Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 100) : 0;
        operationBusy = true;
        if (!stopping) videoStarting = true;
        updateUi();
        statusLabel.setText(stopping ? "Остановка видео…" : "Запуск видео…");
        PtpClient session = app.getSession();
        app.getExecutor().execute(() -> {
            Throwable error = null;
            try {
                if (stopping) session.stopMovieRecording(elapsed);
                else session.startMovieRecording();
            } catch (Throwable t) {
                error = t;
            }
            final Throwable failure = error;
            SwingUtilities.invokeLater(() -> {
                operationBusy = false;
                if (!visible) {
                    updateUi();
                    return;
                }
                if (failure != null) {
                    videoStarting = false;
                    updateUi();
                    statusLabel.setText((stopping ? "Ошибка остановки видео: "
                            : "Ошибка запуска видео: ") + PtpErrors.friendly(failure));
                    return;
                }
                if (stopping) {
                    recording = false;
                    videoStarting = false;
                    recordingStartedAt = 0;
                    stopRecordingTimer();
                    statusLabel.setText("Видео остановлено");
                    app.onPhotoTaken();
                } else {
                    videoStarting = false;
                    recording = true;
                    recordingStartedAt = System.currentTimeMillis();
                    startRecordingTimer();
                    statusLabel.setText("Идёт запись видео");
                    hintLabel.setText("Во время записи камера может отдавать неполный список файлов.");
                }
                updateUi();
            });
        });
    }

    private void startRecordingTimer() {
        recordingTimer.start();
        updateRecordingLabel();
    }

    private void stopRecordingTimer() {
        recordingTimer.stop();
        recordingLabel.setText(" ");
    }

    private void updateRecordingLabel() {
        if (!recording) {
            recordingLabel.setText(" ");
            return;
        }
        long seconds = Math.max(0, (System.currentTimeMillis() - recordingStartedAt) / 1000);
        recordingLabel.setText(String.format(Locale.US, "Запись %02d:%02d",
                seconds / 60, seconds % 60));
    }

    private void showImage(BufferedImage image) {
        if (image == null) return;
        int maxWidth = Math.max(200, previewLabel.getWidth() - 8);
        int maxHeight = Math.max(150, previewLabel.getHeight() - 8);
        double scale = Math.min((double) maxWidth / image.getWidth(),
                (double) maxHeight / image.getHeight());
        if (scale <= 0) scale = 1.0;
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        previewLabel.setText(null);
        previewLabel.setIcon(new ImageIcon(scaled));
    }
}
