package ru.miacomsoft.mysnapbridge360170.pairing;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Minimal PTP/IP client for KeyMission over camera Wi-Fi (port 15740).
 * Follows the handshake/friendly-name/initiator GUID used by SnapBridge 360/170.
 */
public final class PtpClient {
    public interface Listener {
        void onLog(String message);

        void onStatus(String message);

        void onFinished(boolean success, String message);

        void onConnected();
    }

    public interface DownloadProgress {
        void onProgress(long received, long total);
    }

    public static final class PtpObject {
        public final int handle;
        public final int storageId;
        public final int format;
        public final long size;
        public final String name;

        public PtpObject(int handle, int storageId, int format, long size, String name) {
            this.handle = handle;
            this.storageId = storageId;
            this.format = format;
            this.size = size;
            this.name = name;
        }
    }

    public static final class DeviceProperty {
        public final int propertyId;
        public final int dataType;
        public final int getSet;
        public final byte[] currentValue;
        public final int formFlag;
        public final List<byte[]> enumValues;
        public final byte[] rangeMin;
        public final byte[] rangeMax;
        public final byte[] rangeStep;

        DeviceProperty(int propertyId, int dataType, int getSet, byte[] currentValue,
                       int formFlag, List<byte[]> enumValues, byte[] rangeMin, byte[] rangeMax, byte[] rangeStep) {
            this.propertyId = propertyId;
            this.dataType = dataType;
            this.getSet = getSet;
            this.currentValue = currentValue;
            this.formFlag = formFlag;
            this.enumValues = enumValues;
            this.rangeMin = rangeMin;
            this.rangeMax = rangeMax;
            this.rangeStep = rangeStep;
        }
    }

    private static final int PTP_PORT = 15740;
    private static final UUID INITIATOR_UUID = UUID.fromString("00112233-4455-6677-8899-AABBCCDDEEFF");
    private static final String INITIATOR_NAME = "iOS Device";
    private static final long MAX_DOWNLOAD = 80L * 1024 * 1024;

    private static final int CMD_GET_DEVICE_INFO = 0x1001;
    private static final int CMD_OPEN_SESSION = 0x1002;
    private static final int CMD_CLOSE_SESSION = 0x1003;
    private static final int CMD_GET_STORAGE_IDS = 0x1004;
    private static final int CMD_FORMAT_STORE = 0x100F;
    private static final int CMD_DELETE_OBJECT = 0x100B;
    private static final int CMD_GET_OBJECT_HANDLES = 0x1007;
    private static final int CMD_GET_OBJECT_INFO = 0x1008;
    private static final int CMD_GET_OBJECT = 0x1009;
    private static final int CMD_GET_DEVICE_PROP_DESC = 0x1014;
    private static final int CMD_GET_DEVICE_PROP_VALUE = 0x1015;
    private static final int CMD_SET_DEVICE_PROP_VALUE = 0x1016;
    private static final int CMD_CHANGE_CAMERA_MODE = 37058; // Nikon: camera/host mode
    private static final int CMD_RELEASE_START = 37383;      // Nikon: release/record start
    private static final int CMD_MOVIE_START = 0x920B;       // KeyMission 360: start movie
    private static final int CMD_MOVIE_STOP = 0x920A;        // KeyMission 360: stop movie
    private static final int CMD_LIVE_VIEW_START = 37377;
    private static final int CMD_LIVE_VIEW_END = 37378;
    private static final int CMD_LIVE_VIEW_GET = 37379;
    private static final int CMD_REGISTER_REMOTE = 0x9611;

    private final Context context;
    private final String host;
    private final Listener listener;
    private final boolean keepOpen;

    private Socket cmdSocket;
    private Socket eventSocket;
    private DataInputStream cmdIn;
    private DataInputStream eventIn;
    private OutputStream cmdOut;
    private OutputStream eventOut;
    // SnapBridge's PTP engine returns -1 for the first pre-session command and
    // then uses 0 for OpenSession (see the original PTP transport).
    private int transactionId = -1;
    private int connectionNumber;
    private boolean sessionOpen;
    private String cameraModel = "";
    private String cameraSerial = "";
    private String downloadedName = "";
    private long downloadedSize = 0;
    private final List<Integer> supportedProperties = new ArrayList<>();
    private volatile boolean connected;

    public PtpClient(Context context, String host, Listener listener) {
        this(context, host, listener, false);
    }

    public PtpClient(Context context, String host, Listener listener, boolean keepOpen) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.listener = listener;
        this.keepOpen = keepOpen;
    }

    public void start() {
        Thread thread = new Thread(this::run, "PtpClient");
        thread.start();
    }

    private void log(String msg) {
        listener.onLog("PTP: " + msg);
    }

    private void run() {
        if (keepOpen) {
            runPersistent();
            return;
        }
        try {
            log("connecting to " + host + ":" + PTP_PORT);
            listener.onStatus("PTP: connecting to " + host + "...");
            connectAndHandshake();
            boolean infoOk = getDeviceInfo();
            openSession();
            if (!infoOk) {
                getDeviceInfo();
            }
            listAndMaybeDownload();
            try {
                execute(CMD_CLOSE_SESSION, new int[0], 1);
            } catch (Exception e) {
                log("CloseSession: " + e);
            }
            String summary = "PTP " + cameraModel + " " + cameraSerial
                    + (downloadedName.isEmpty() ? "" : ", saved " + downloadedName + " (" + downloadedSize + " bytes)");
            listener.onStatus("PTP OK: " + summary);
            listener.onFinished(true, summary);
        } catch (Throwable t) {
            log("failed: " + t);
            listener.onStatus("PTP failed: " + t);
            listener.onFinished(false, String.valueOf(t));
        } finally {
            closeQuietly();
        }
    }

    private void runPersistent() {
        try {
            log("connecting to " + host + ":" + PTP_PORT);
            listener.onStatus("PTP: connecting to " + host + "...");
            connectAndHandshake();
            boolean infoOk = getDeviceInfo();
            openSession();
            if (!infoOk) {
                getDeviceInfo();
            }
            connected = true;
            listener.onStatus("PTP ready: " + cameraModel + " " + cameraSerial);
            listener.onConnected();
        } catch (Throwable t) {
            log("failed: " + t);
            listener.onStatus("PTP failed: " + t);
            listener.onFinished(false, String.valueOf(t));
            closeQuietly();
        }
    }

    public boolean isConnected() {
        return connected;
    }

    public synchronized List<Integer> getSupportedProperties() {
        return new ArrayList<>(supportedProperties);
    }

    public synchronized void close() {
        connected = false;
        try {
            execute(CMD_CLOSE_SESSION, new int[0], 1);
        } catch (Exception e) {
            log("CloseSession: " + e);
        }
        closeQuietly();
    }

    public synchronized List<PtpObject> listObjects() throws IOException {
        requireConnected();
        List<PtpObject> result = new ArrayList<>();
        Response sr = execute(CMD_GET_STORAGE_IDS, new int[0], 1);
        if (sr.code != 0x2001 || sr.data == null) {
            throw new IOException(String.format("GetStorageIDs 0x%04X", sr.code));
        }
        long[] storageIds = parseU32Array(sr.data);
        for (long storageId : storageIds) {
            Response hr = execute(CMD_GET_OBJECT_HANDLES, new int[]{(int) storageId, 0, 0}, 1);
            if (hr.code != 0x2001 || hr.data == null) {
                log("GetObjectHandles failed for storage " + storageId);
                continue;
            }
            long[] handles = parseU32Array(hr.data);
            log("storage " + storageId + " handles=" + handles.length);
            for (long handleLong : handles) {
                int handle = (int) handleLong;
                try {
                    Response ir = execute(CMD_GET_OBJECT_INFO, new int[]{handle}, 1);
                    if (ir.code != 0x2001 || ir.data == null) {
                        log("GetObjectInfo failed handle=0x" + Integer.toHexString(handle)
                                + " code=0x" + Integer.toHexString(ir.code));
                        continue;
                    }
                    PtpObject obj = parseObjectInfo(ir.data, handle, (int) storageId);
                    if (obj == null) continue;
                    result.add(obj);
                    log("object handle=0x" + Integer.toHexString(handle)
                            + " name=" + obj.name + " size=" + obj.size
                            + " format=0x" + Integer.toHexString(obj.format));
                } catch (Exception e) {
                    log("object parse failed handle=0x" + Integer.toHexString(handle) + ": " + e);
                }
            }
        }
        return result;
    }

    public synchronized byte[] getObject(int handle) throws IOException {
        requireConnected();
        Response r = execute(CMD_GET_OBJECT, new int[]{handle}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("GetObject handle=0x%X response=0x%04X", handle, r.code));
        }
        return r.data == null ? new byte[0] : r.data;
    }

    /**
     * Streams an object straight to a file/MediaStore stream, so large videos do not
     * have to fit into the Java heap on old phones.
     */
    public synchronized long downloadObject(int handle, OutputStream out) throws IOException {
        return downloadObject(handle, out, null);
    }

    public synchronized long downloadObject(int handle, OutputStream out, DownloadProgress progress) throws IOException {
        requireConnected();
        int txn = transactionId++;
        int length = 22; // command packet + one handle parameter
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(length);
        b.putInt(6);
        b.putInt(1);
        b.putShort((short) CMD_GET_OBJECT);
        b.putInt(txn);
        b.putInt(handle);
        cmdOut.write(b.array());
        cmdOut.flush();
        long written = 0;
        for (int guard = 0; guard < 100000; guard++) {
            Packet p = readPacket(cmdIn);
            if (p.type == 7) {
                ByteBuffer rb = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                int code = rb.getShort() & 0xFFFF;
                rb.getInt();
                log(String.format("GetObject 0x%X streamed %d bytes, response=0x%04X", handle, written, code));
                if (code != 0x2001) {
                    throw new IOException(String.format("GetObject handle=0x%X response=0x%04X", handle, code));
                }
                return written;
            }
            if (p.type == 9) {
                ByteBuffer db = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                int dataTxn = db.getInt();
                long total = db.getLong();
                log("GetObject data start txn=" + dataTxn + " total=" + total);
                written += readDataChunksToStream(out, dataTxn, total, written, progress);
            } else if (p.type == 8) {
                log("event packet during download");
            } else {
                log("unexpected packet during download type=" + p.type);
            }
        }
        throw new IOException("download timeout");
    }

    private long readDataChunksToStream(OutputStream out, int expectedTxn, long total,
                                        long already, DownloadProgress progress) throws IOException {
        long written = 0;
        long lastProgress = 0;
        for (int guard = 0; guard < 100000; guard++) {
            Packet p = readPacket(cmdIn);
            if (p.type == 8) {
                continue;
            }
            if (p.type != 10 && p.type != 12) {
                throw new IOException("unexpected data packet type " + p.type);
            }
            ByteBuffer b = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
            int txn = b.getInt();
            if (txn != expectedTxn) {
                log("download data txn mismatch expected=" + expectedTxn + " got=" + txn);
            }
            out.write(p.payload, 4, p.payload.length - 4);
            written += p.payload.length - 4;
            if (progress != null) {
                long now = System.currentTimeMillis();
                if (p.type == 12 || now - lastProgress >= 200) {
                    lastProgress = now;
                    progress.onProgress(already + written, total);
                }
            }
            if (p.type == 12) {
                return written;
            }
        }
        throw new IOException("data chunks too many");
    }

    public synchronized byte[] getPropertyValue(int property) throws IOException {
        requireConnected();
        Response r = execute(CMD_GET_DEVICE_PROP_VALUE, new int[]{property}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("GetDevicePropValue 0x%X response=0x%04X", property, r.code));
        }
        return r.data == null ? new byte[0] : r.data;
    }

    public synchronized byte[] getPropertyDescriptor(int property) throws IOException {
        requireConnected();
        Response r = execute(CMD_GET_DEVICE_PROP_DESC, new int[]{property}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("GetDevicePropDesc 0x%X response=0x%04X", property, r.code));
        }
        return r.data == null ? new byte[0] : r.data;
    }

    public synchronized DeviceProperty getDeviceProperty(int property) throws IOException {
        return parseDeviceProperty(getPropertyDescriptor(property));
    }

    public static DeviceProperty parseDeviceProperty(byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int propertyId = b.getShort() & 0xFFFF;
        int dataType = b.getShort() & 0xFFFF;
        int getSet = b.get() & 0xFF;
        readDescriptorValue(b, dataType); // factory default
        byte[] current = readDescriptorValue(b, dataType);
        int formFlag = b.get() & 0xFF;
        List<byte[]> enumValues = null;
        byte[] rangeMin = null;
        byte[] rangeMax = null;
        byte[] rangeStep = null;
        if (formFlag == 1) {
            rangeMin = readDescriptorValue(b, dataType);
            rangeMax = readDescriptorValue(b, dataType);
            rangeStep = readDescriptorValue(b, dataType);
        } else if (formFlag == 2) {
            int count = b.getShort() & 0xFFFF;
            enumValues = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                enumValues.add(readDescriptorValue(b, dataType));
            }
        }
        return new DeviceProperty(propertyId, dataType, getSet, current, formFlag,
                enumValues, rangeMin, rangeMax, rangeStep);
    }

    private static byte[] readDescriptorValue(ByteBuffer b, int dataType) {
        if (dataType == 0xFFFF) {
            int length = b.get() & 0xFF;
            byte[] bytes = new byte[length * 2];
            b.get(bytes);
            return bytes;
        }
        int size;
        switch (dataType) {
            case 1:
            case 2:
                size = 1;
                break;
            case 3:
            case 4:
                size = 2;
                break;
            case 5:
            case 6:
                size = 4;
                break;
            case 7:
            case 8:
                size = 8;
                break;
            case 9:
            case 10:
                size = 16;
                break;
            default:
                throw new IllegalArgumentException("unknown PTP data type " + dataType);
        }
        byte[] bytes = new byte[size];
        b.get(bytes);
        return bytes;
    }

    public static long decodeValue(byte[] value, int dataType) {
        if (value == null) return 0;
        ByteBuffer b = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        switch (dataType) {
            case 1:
            case 2:
                return b.get() & 0xFFL;
            case 3:
            case 4:
                return b.getShort() & 0xFFFFL;
            case 5:
            case 6:
                return b.getInt() & 0xFFFFFFFFL;
            case 7:
            case 8:
                return b.getLong();
            default:
                throw new IllegalArgumentException("not a numeric PTP type: " + dataType);
        }
    }

    public static byte[] encodeValue(long value, int dataType) {
        switch (dataType) {
            case 1:
            case 2:
                return new byte[]{(byte) value};
            case 3:
            case 4:
                return ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) value).array();
            case 5:
            case 6:
                return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) value).array();
            case 7:
            case 8:
                return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array();
            default:
                throw new IllegalArgumentException("not a numeric PTP type: " + dataType);
        }
    }

    public static byte[] encodeStringValue(String value) {
        String text = value == null ? "" : value;
        if (text.length() > 254) {
            text = text.substring(0, 254);
        }
        ByteBuffer buffer = ByteBuffer.allocate(1 + (text.length() + 1) * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) (text.length() + 1));
        for (int i = 0; i < text.length(); i++) {
            buffer.putChar(text.charAt(i));
        }
        buffer.putChar('\0');
        return buffer.array();
    }

    public synchronized void setPropertyValue(int property, byte[] value) throws IOException {
        requireConnected();
        Response r = executeDataOut(CMD_SET_DEVICE_PROP_VALUE, new int[]{property}, value);
        if (r.code != 0x2001) {
            throw new IOException(String.format("SetDevicePropValue 0x%X response=0x%04X", property, r.code));
        }
    }

    public synchronized void registerRemote() throws IOException {
        requireConnected();
        Response r = execute(CMD_REGISTER_REMOTE, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("RegisterRemote response=0x%04X", r.code));
        }
    }

    public synchronized void formatCard() throws IOException {
        requireConnected();
        Response storageResponse = execute(CMD_GET_STORAGE_IDS, new int[0], 1);
        if (storageResponse.code != 0x2001 || storageResponse.data == null) {
            throw new IOException(String.format("GetStorageIDs 0x%04X", storageResponse.code));
        }
        long[] storageIds = parseU32Array(storageResponse.data);
        if (storageIds.length == 0) {
            throw new IOException("Карта памяти не найдена");
        }
        long storageId = storageIds[0];
        log("FormatStore storage=" + storageId);
        Response response = execute(CMD_FORMAT_STORE, new int[]{(int) storageId}, 1);
        if (response.code != 0x2001) {
            throw new IOException(String.format("FormatStore 0x%04X", response.code));
        }
        log("FormatStore OK");
    }

    /**
     * Deletes one object from the camera card. Nikon's PTP implementation returns
     * a small data-in payload for DeleteObject, which execute() drains as usual.
     */
    public synchronized void deleteObject(int handle) throws IOException {
        requireConnected();
        Response response = execute(CMD_DELETE_OBJECT, new int[]{handle}, 1);
        if (response.code != 0x2001) {
            throw new IOException(String.format("DeleteObject 0x%04X", response.code));
        }
        log("DeleteObject handle=0x" + Integer.toHexString(handle) + " -> 0x2001");
    }

    /** Switch the camera between normal camera mode (0) and remote-shooting host mode (1). */
    public synchronized void setHostMode(int mode) throws IOException {
        requireConnected();
        Response r = execute(CMD_CHANGE_CAMERA_MODE, new int[]{mode}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("ChangeCameraMode(%d) response=0x%04X", mode, r.code));
        }
        log("ChangeCameraMode -> " + mode);
    }

    /** Still photography (KeyMission 360 uses 0x9207 with -1). */
    public synchronized void captureStill() throws IOException {
        requireConnected();
        Response r = execute(CMD_RELEASE_START, new int[]{-1, 0, 0, 0}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("CaptureStill response=0x%04X", r.code));
        }
        log("CaptureStill -> 0x2001");
    }

    /** Start movie recording (KeyMission 360 has swapped movie opcodes vs DSLRs). */
    public synchronized void startMovieRecording() throws IOException {
        requireConnected();
        Response r = execute(CMD_MOVIE_START, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("StartMovie response=0x%04X", r.code));
        }
        log("StartMovie -> 0x2001");
    }

    /** Stop movie recording (0x920A on KeyMission 360). */
    public synchronized void stopMovieRecording(int elapsedTenths) throws IOException {
        requireConnected();
        Response r = execute(CMD_MOVIE_STOP, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("StopMovie response=0x%04X", r.code));
        }
        log("StopMovie -> 0x2001");
    }

    public synchronized void startLiveView() throws IOException {
        requireConnected();
        Response r = execute(CMD_LIVE_VIEW_START, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("StartLiveView response=0x%04X", r.code));
        }
        log("StartLiveView -> 0x2001");
    }

    public synchronized void stopLiveView() throws IOException {
        requireConnected();
        Response r = execute(CMD_LIVE_VIEW_END, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("EndLiveView response=0x%04X", r.code));
        }
        log("EndLiveView -> 0x2001");
    }

    public synchronized byte[] getLiveViewJpeg() throws IOException {
        requireConnected();
        Response r = execute(CMD_LIVE_VIEW_GET, new int[0], 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("GetLiveViewImage response=0x%04X", r.code));
        }
        byte[] jpeg = extractLiveViewJpeg(r.data);
        if (jpeg == null) {
            throw new IOException("GetLiveViewImage: no JPEG data");
        }
        return jpeg;
    }

    private static byte[] extractLiveViewJpeg(byte[] data) {
        if (data == null || data.length < 4) return null;
        int declared = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
        // KeyMission 5/6 wrapper: 384-byte header, then a JPEG of the declared length.
        if (data.length >= 384 + 2 && declared > 0 && 384 + declared <= data.length
                && (data[384] & 0xFF) == 0xFF && (data[385] & 0xFF) == 0xD8) {
            return Arrays.copyOfRange(data, 384, 384 + declared);
        }
        for (int i = 0; i + 2 < data.length; i++) {
            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD8
                    && (data[i + 2] & 0xFF) == 0xFF) {
                return Arrays.copyOfRange(data, i, data.length);
            }
        }
        return null;
    }

    private void requireConnected() throws IOException {
        if (!connected) {
            throw new IOException("PTP session is not connected");
        }
    }

    // ---------------------------------------------------------------- PTP/IP handshake

    private Socket openSocket() throws IOException {
        IOException last = null;
        for (int i = 0; i < 5; i++) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, PTP_PORT), 8000);
                s.setSoTimeout(60000);
                s.setTcpNoDelay(true);
                return s;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last == null ? new IOException("connect failed") : last;
    }

    private void connectAndHandshake() throws IOException {
        cmdSocket = openSocket();
        cmdIn = new DataInputStream(new BufferedInputStream(cmdSocket.getInputStream()));
        cmdOut = new BufferedOutputStream(cmdSocket.getOutputStream());

        byte[] init = buildInitCommand();
        cmdOut.write(init);
        cmdOut.flush();
        Packet ack = readPacket(cmdIn);
        log("init ack type=" + ack.type + " payload=" + ack.payload.length);
        if (ack.type == 5) {
            int reason = ack.payload.length >= 4
                    ? ByteBuffer.wrap(ack.payload).order(ByteOrder.LITTLE_ENDIAN).getInt() : -1;
            throw new IOException("init rejected, reason=" + reason);
        }
        if (ack.type != 2) {
            throw new IOException("unexpected init ack type " + ack.type);
        }
        ByteBuffer b = ByteBuffer.wrap(ack.payload).order(ByteOrder.LITTLE_ENDIAN);
        connectionNumber = b.getInt();
        byte[] cameraUuid = new byte[16];
        b.get(cameraUuid);
        int nameLength = ack.payload.length - 4 - 16 - 4;
        if (nameLength > 0) {
            byte[] name = new byte[nameLength];
            b.get(name);
        }
        int protocolVersion = b.getInt();
        log("init ack connection=" + connectionNumber + " version=" + protocolVersion);

        eventSocket = openSocket();
        eventIn = new DataInputStream(new BufferedInputStream(eventSocket.getInputStream()));
        eventOut = new BufferedOutputStream(eventSocket.getOutputStream());
        ByteBuffer evt = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        evt.putInt(12);
        evt.putInt(3);
        evt.putInt(connectionNumber);
        eventOut.write(evt.array());
        eventOut.flush();
        Packet evtAck = readPacket(eventIn);
        log("event init ack type=" + evtAck.type + " payload=" + evtAck.payload.length);
        if (evtAck.type == 5) {
            int reason = evtAck.payload.length >= 4
                    ? ByteBuffer.wrap(evtAck.payload).order(ByteOrder.LITTLE_ENDIAN).getInt() : -1;
            log("event init ack reason=" + reason);
            if (reason != 0) {
                throw new IOException("event channel rejected, reason=" + reason);
            }
        } else if (evtAck.type != 4) {
            log("unexpected event init ack type " + evtAck.type + " (continuing)");
        }
    }

    private byte[] buildInitCommand() throws IOException {
        byte[] nameUtf16 = INITIATOR_NAME.getBytes(StandardCharsets.UTF_16);
        int total = 4 + 4 + 16 + nameUtf16.length + 4;
        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(total);
        b.putInt(1);
        ByteBuffer guid = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        guid.putLong(INITIATOR_UUID.getMostSignificantBits());
        guid.putLong(INITIATOR_UUID.getLeastSignificantBits());
        b.put(guid.array());
        b.put(nameUtf16, 2, nameUtf16.length - 2);
        b.putShort((short) 0);
        b.putInt(0x00010000);
        return b.array();
    }

    // ---------------------------------------------------------------- PTP/IP commands

    private static final class Packet {
        final int type;
        final byte[] payload;

        Packet(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    private static final class Response {
        final int code;
        final int transaction;
        final int[] params;
        final byte[] data;

        Response(int code, int transaction, int[] params, byte[] data) {
            this.code = code;
            this.transaction = transaction;
            this.params = params;
            this.data = data;
        }
    }

    private Packet readPacket(DataInputStream in) throws IOException {
        byte[] header = new byte[8];
        in.readFully(header);
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int length = h.getInt();
        int type = h.getInt();
        if (length < 8 || length > 256 * 1024 * 1024) {
            throw new IOException("bad PTP/IP packet length " + length);
        }
        byte[] payload = new byte[length - 8];
        in.readFully(payload);
        return new Packet(type, payload);
    }

    private Response execute(int command, int[] params, int dataPhase) throws IOException {
        int txn = transactionId++;
        int length = 18 + params.length * 4;
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(length);
        b.putInt(6);
        b.putInt(dataPhase);
        b.putShort((short) command);
        b.putInt(txn);
        for (int p : params) {
            b.putInt(p);
        }
        cmdOut.write(b.array());
        cmdOut.flush();
        log(String.format("CMD 0x%04X txn=%d params=%s", command, txn, Arrays.toString(params)));

        ByteArrayOutputStream data = null;
        for (int guard = 0; guard < 100000; guard++) {
            Packet p = readPacket(cmdIn);
            if (p.type == 7) {
                ByteBuffer rb = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                int code = rb.getShort() & 0xFFFF;
                int rtx = rb.getInt();
                int n = Math.max(0, (p.payload.length - 6) / 4);
                int[] rp = new int[n];
                for (int i = 0; i < n; i++) {
                    rp[i] = rb.getInt();
                }
                byte[] d = data == null ? null : data.toByteArray();
                log(String.format("RES 0x%04X txn=%d params=%s data=%d", code, rtx, Arrays.toString(rp),
                        d == null ? -1 : d.length));
                return new Response(code, rtx, rp, d);
            }
            if (p.type == 9) {
                ByteBuffer db = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                int dataTxn = db.getInt();
                long totalLength = db.getLong();
                if (data == null) {
                    int cap = (int) Math.min(Math.max(totalLength, 64), 8 * 1024 * 1024);
                    data = new ByteArrayOutputStream(Math.max(cap, 64));
                }
                log("data-in txn=" + dataTxn + " total=" + totalLength);
                readDataChunks(data, dataTxn);
            } else if (p.type == 8) {
                log("event packet on command channel, payload=" + p.payload.length);
            } else if (p.type == 10 || p.type == 12) {
                log("unexpected standalone data packet type=" + p.type);
            } else {
                log("unexpected packet type=" + p.type);
            }
        }
        throw new IOException("too many packets");
    }

    private void readDataChunks(ByteArrayOutputStream data, int expectedTxn) throws IOException {
        for (int guard = 0; guard < 100000; guard++) {
            Packet p = readPacket(cmdIn);
            if (p.type == 8) {
                log("event packet during data, payload=" + p.payload.length);
                continue;
            }
            if (p.type != 10 && p.type != 12) {
                throw new IOException("unexpected data packet type " + p.type);
            }
            ByteBuffer b = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
            int txn = b.getInt();
            if (txn != expectedTxn) {
                log("data txn mismatch: expected=" + expectedTxn + " got=" + txn);
            }
            byte[] chunk = new byte[p.payload.length - 4];
            b.get(chunk);
            data.write(chunk);
            if (p.type == 12) {
                return;
            }
        }
        throw new IOException("data chunks too many");
    }

    private Response executeDataOut(int command, int[] params, byte[] data) throws IOException {
        int txn = transactionId++;
        int length = 18 + params.length * 4;
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(length);
        b.putInt(6);
        b.putInt(2);
        b.putShort((short) command);
        b.putInt(txn);
        for (int p : params) {
            b.putInt(p);
        }
        cmdOut.write(b.array());
        cmdOut.flush();

        ByteBuffer start = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        start.putInt(20);
        start.putInt(9);
        start.putInt(txn);
        start.putLong(data.length);
        cmdOut.write(start.array());

        ByteBuffer chunk = ByteBuffer.allocate(12 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        chunk.putInt(12 + data.length);
        chunk.putInt(12);
        chunk.putInt(txn);
        chunk.put(data);
        cmdOut.write(chunk.array());
        cmdOut.flush();

        for (int guard = 0; guard < 10000; guard++) {
            Packet p = readPacket(cmdIn);
            if (p.type == 7) {
                ByteBuffer rb = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                int code = rb.getShort() & 0xFFFF;
                int rtx = rb.getInt();
                int n = Math.max(0, (p.payload.length - 6) / 4);
                int[] rp = new int[n];
                for (int i = 0; i < n; i++) {
                    rp[i] = rb.getInt();
                }
                log(String.format("DATAOUT 0x%04X -> RES 0x%04X txn=%d", command, code, rtx));
                return new Response(code, rtx, rp, null);
            }
            if (p.type == 8) {
                log("event packet during data-out, payload=" + p.payload.length);
            } else {
                log("unexpected packet during data-out type=" + p.type);
            }
        }
        throw new IOException("data-out response timeout");
    }

    // ---------------------------------------------------------------- PTP operations

    private boolean getDeviceInfo() throws IOException {
        Response r = execute(CMD_GET_DEVICE_INFO, new int[0], 1);
        if (r.code != 0x2001 || r.data == null) {
            log("GetDeviceInfo failed: response=" + String.format("0x%04X", r.code));
            return false;
        }
        try {
            parseDeviceInfo(r.data);
            listener.onStatus("PTP: " + cameraModel + " SN " + cameraSerial);
            return true;
        } catch (Exception e) {
            log("GetDeviceInfo parse failed: " + e + " rawLength=" + r.data.length);
            return false;
        }
    }

    private void openSession() throws IOException {
        Response r = execute(CMD_OPEN_SESSION, new int[]{1}, 1);
        if (r.code != 0x2001) {
            throw new IOException(String.format("OpenSession failed 0x%04X", r.code));
        }
        sessionOpen = true;
        log("session opened");
    }

    private void listAndMaybeDownload() throws IOException {
        Response sr = execute(CMD_GET_STORAGE_IDS, new int[0], 1);
        if (sr.code != 0x2001 || sr.data == null) {
            log("GetStorageIDs failed");
            return;
        }
        long[] storageIds = parseU32Array(sr.data);
        log("storageIds=" + Arrays.toString(storageIds));
        if (storageIds.length == 0) {
            return;
        }
        long storage = storageIds[0];
        Response hr = execute(CMD_GET_OBJECT_HANDLES, new int[]{(int) storage, 0, 0}, 1);
        if (hr.code != 0x2001 || hr.data == null) {
            log("GetObjectHandles failed");
            return;
        }
        long[] handles = parseU32Array(hr.data);
        log("objectHandles=" + handles.length + (handles.length > 0 ? " first=" + Long.toHexString(handles[0]) : ""));
        if (handles.length == 0) {
            return;
        }
        for (int i = 0; i < Math.min(handles.length, 8); i++) {
            int handle = (int) handles[i];
            String fileName = getObjectName(handle);
            log("object " + i + " handle=0x" + Integer.toHexString(handle) + " name=" + fileName);
            Response gr = execute(CMD_GET_OBJECT, new int[]{handle}, 1);
            if (gr.code == 0x2001 && gr.data != null && gr.data.length > 0) {
                if (gr.data.length > MAX_DOWNLOAD) {
                    log("object too large: " + gr.data.length + " bytes");
                    return;
                }
                saveObject(fileName, handle, gr.data);
                return;
            }
        }
    }

    private String getObjectName(int handle) {
        try {
            Response r = execute(CMD_GET_OBJECT_INFO, new int[]{handle}, 1);
            if (r.code != 0x2001 || r.data == null) {
                return null;
            }
            PtpObject obj = parseObjectInfo(r.data, handle, 0);
            return obj == null ? null : obj.name;
        } catch (Exception e) {
            log("GetObjectInfo failed handle=0x" + Integer.toHexString(handle) + ": " + e);
            return null;
        }
    }

    private PtpObject parseObjectInfo(byte[] data, int handleHint, int storageId) {
        PtpObject nikon = null;
        PtpObject standard = null;
        try {
            nikon = parseObjectInfoLayout(data, handleHint, storageId, false);
        } catch (Exception e) {
            log("objectInfo Nikon layout parse failed: " + e);
        }
        try {
            standard = parseObjectInfoLayout(data, handleHint, storageId, true);
        } catch (Exception e) {
            log("objectInfo standard layout parse failed: " + e);
        }
        if (nikon != null || standard != null) {
            log("objectInfo handle=0x" + Integer.toHexString(handleHint)
                    + " nikon=" + (nikon == null ? "null" : "'" + nikon.name + "'/" + nikon.size + "/0x" + Integer.toHexString(nikon.format))
                    + " standard=" + (standard == null ? "null" : "'" + standard.name + "'/" + standard.size + "/0x" + Integer.toHexString(standard.format)));
        }
        if (nikon != null && plausibleName(nikon.name) && mediaExtension(nikon.name)) {
            return nikon;
        }
        if (standard != null && plausibleName(standard.name) && mediaExtension(standard.name)) {
            return standard;
        }
        if (nikon != null && plausibleName(nikon.name)) {
            return nikon;
        }
        if (standard != null && plausibleName(standard.name)) {
            return standard;
        }
        return nikon != null ? nikon : standard;
    }

    private PtpObject parseObjectInfoLayout(byte[] data, int handleHint, int storageId, boolean withStorageId) {
        Reader r = new Reader(data);
        r.u32(); // keyMission responses omit the object handle here; use the requested handle
        int storage = withStorageId ? (int) r.u32() : storageId;
        int format = r.u16();
        r.u16(); // protection
        long size = r.u32();
        r.u16(); // thumb format
        r.u32(); // thumb size
        r.u32(); // thumb width
        r.u32(); // thumb height
        r.u32(); // image width
        r.u32(); // image height
        r.u32(); // bit depth
        r.u32(); // parent
        r.u16(); // association type
        r.u32(); // association desc
        r.u32(); // sequence
        String name = r.ptpString();
        return new PtpObject(handleHint, storage, format, size, name == null ? "" : name);
    }

    private static boolean plausibleName(String name) {
        if (name == null || name.isEmpty() || name.length() > 260) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 && c != '\t') return false;
        }
        return true;
    }

    private static boolean mediaExtension(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".nef")
                || lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".avi")
                || lower.endsWith(".mrv") || lower.endsWith(".tif") || lower.endsWith(".tiff");
    }

    private void saveObject(String name, int handle, byte[] data) {
        String fileName = name;
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = "object_" + Integer.toHexString(handle);
        }
        fileName = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (!fileName.contains(".")) {
            fileName += extensionFor(data);
        }
        File base = context.getExternalFilesDir(null);
        if (base == null) {
            base = context.getFilesDir();
        }
        File dir = new File(base, "ptp");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File file = new File(dir, fileName);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            downloadedName = file.getAbsolutePath();
            downloadedSize = data.length;
            log("SAVED " + file.getAbsolutePath() + " bytes=" + data.length);
        } catch (IOException e) {
            log("save failed: " + e);
        }
    }

    private static String extensionFor(byte[] data) {
        if (data.length >= 12
                && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            String brand = new String(data, 8, 4, StandardCharsets.US_ASCII);
            return brand.startsWith("qt") ? ".mov" : ".mp4";
        }
        if (data.length >= 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
            return ".jpg";
        }
        if (data.length >= 4) {
            boolean tiff = (data[0] == 'I' && data[1] == 'I' && (data[2] & 0xFF) == 0x2A && data[3] == 0)
                    || (data[0] == 'M' && data[1] == 'M' && data[2] == 0 && (data[3] & 0xFF) == 0x2A);
            if (tiff) {
                return ".nef";
            }
        }
        return ".bin";
    }

    private String getCameraModel() {
        return cameraModel;
    }

    private void parseDeviceInfo(byte[] data) {
        Reader r = new Reader(data);
        r.u16(); // standard version
        r.u32(); // vendor extension id
        r.u16(); // vendor extension version
        r.ptpString(); // vendor extension desc
        r.u16(); // functional mode
        r.skipArray(); // operations
        r.skipArray(); // events
        long[] properties = r.readArray();
        r.skipArray(); // capture formats
        r.skipArray(); // image formats
        supportedProperties.clear();
        for (long property : properties) {
            supportedProperties.add((int) property);
        }
        String manufacturer = r.ptpString();
        cameraModel = r.ptpString();
        String version = r.ptpString();
        cameraSerial = r.ptpString();
        log("device manufacturer=" + manufacturer + " model=" + cameraModel
                + " firmware=" + version + " serial=" + cameraSerial);
        log("device properties count=" + supportedProperties.size());
    }

    private static long[] parseU32Array(byte[] data) {
        Reader r = new Reader(data);
        long count = r.u32();
        if (count > 100000) {
            throw new IllegalArgumentException("array too large: " + count);
        }
        long[] out = new long[(int) count];
        for (int i = 0; i < out.length; i++) {
            out[i] = r.u32();
        }
        return out;
    }

    private static final class Reader {
        private final ByteBuffer b;

        Reader(byte[] data) {
            b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        }

        int u8() {
            return b.get() & 0xFF;
        }

        int u16() {
            return b.getShort() & 0xFFFF;
        }

        long u32() {
            return b.getInt() & 0xFFFFFFFFL;
        }

        void skipArray() {
            long count = u32();
            if (count > 100000) {
                throw new IllegalArgumentException("array too large");
            }
            b.position(b.position() + (int) count * 2);
        }

        long[] readArray() {
            long count = u32();
            if (count > 100000) {
                throw new IllegalArgumentException("array too large");
            }
            long[] values = new long[(int) count];
            for (int i = 0; i < values.length; i++) {
                values[i] = u16();
            }
            return values;
        }

        String ptpString() {
            int length = u8();
            if (length == 0) {
                return "";
            }
            byte[] bytes = new byte[length * 2];
            b.get(bytes);
            String s = new String(bytes, StandardCharsets.UTF_16LE);
            int nul = s.indexOf('\0');
            if (nul >= 0) {
                s = s.substring(0, nul);
            }
            return s;
        }
    }

    // ---------------------------------------------------------------- misc

    private void closeQuietly() {
        if (sessionOpen) {
            sessionOpen = false;
        }
        if (cmdSocket != null) {
            try {
                cmdSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (eventSocket != null) {
            try {
                eventSocket.close();
            } catch (IOException ignored) {
            }
        }
        cmdSocket = null;
        eventSocket = null;
    }
}
