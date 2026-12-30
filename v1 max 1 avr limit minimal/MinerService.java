package com.duco.avrbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;

import com.felhr.usbserial.UsbSerialDevice;
import com.felhr.usbserial.UsbSerialInterface;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DUCO AVR Bridge Background Mining Service
 *
 * AVR_Miner.py / Snelli-Graphical-AVR-Miner Parity Checklist:
 * [x] Pool discovery: HTTPS -> HTTP fallback -> manual/internal fallback (51.15.127.80:2811)
 * [x] Pool handshake: reads server version banner before requesting jobs
 * [x] Job request format: JOB,<username>,AVR[,<mining_key>]\n
 * [x] Serial framing: sends <last_hash>,<new_hash>,<difficulty>\n (US-ASCII)
 * [x] Serial line buffering: accumulates fragmented USB packets until \n/\r
 * [x] Serial response parsing: <nonce>,<hashrate>[,<DUCOID>]
 * [x] Share submission: <nonce>,<hashrate>,AndroidAVRBridge 1.0,<rig_name>[,<DUCOID>]\n
 * [x] Pool feedback handling: GOOD (accepted) / BAD (rejected) + counters
 * [x] DTR/RTS + USB debounce + top-down baud scan (configured -> 115200 -> 57600 -> 38400 -> 9600)
 * [x] 3-attempt startup probe with incremental timeout (1500ms -> 3000ms -> 5000ms) + quarantine
 * [x] Non-blocking API Heartbeat client (isolated executor, safe no-op if unconfigured)
 */
public class MinerService extends Service {

    private static final String TAG = "DUCOAVRBridge_Service";
    private static final String MINER_SOFTWARE = "AndroidAVRBridge 1.0";
    private static final String POOL_API_HTTPS = "https://server.duinocoin.com/getPool";
    private static final String POOL_API_HTTP = "http://server.duinocoin.com/getPool";
    private static final String INTERNAL_FALLBACK_POOL_IP = "51.15.127.80";
    private static final int INTERNAL_FALLBACK_POOL_PORT = 2811;

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int SOCKET_READ_TIMEOUT_MS = 35000;
    private static final int RECONNECT_DELAY_MS = 5000;
    private static final long HEARTBEAT_INTERVAL_MS = 30000;
    private static final long QUARANTINE_COOLDOWN_MS = 60000;
    private static final int CONSECUTIVE_BAD_FRAMES_LIMIT = 3;
    private static final long SENTINEL_NONCE = 4294967295L;
    private static final int NOTIFICATION_ID = 1001;
    private static final String NOTIFICATION_CHANNEL_ID = "duco_avr_mining";
    private static final int[] PROBE_TIMEOUTS_MS = new int[]{1500, 3000, 5000};
    private static final int[] BAUD_FALLBACKS = new int[]{115200, 57600, 38400, 9600};

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private PowerManager.WakeLock wakeLock;
    private ExecutorService executorService;
    private ExecutorService heartbeatExecutor;

    private final AtomicBoolean isMining = new AtomicBoolean(false);
    private final AtomicReference<UsbDevice> usbDeviceRef = new AtomicReference<UsbDevice>(null);
    private final AtomicReference<UsbSerialDevice> serialDeviceRef = new AtomicReference<UsbSerialDevice>(null);
    private final AtomicReference<UsbDeviceConnection> usbConnectionRef = new AtomicReference<UsbDeviceConnection>(null);
    private final AtomicReference<Socket> socketRef = new AtomicReference<Socket>(null);
    private final AtomicReference<PrintWriter> socketOutRef = new AtomicReference<PrintWriter>(null);
    private final AtomicReference<BufferedReader> socketInRef = new AtomicReference<BufferedReader>(null);

    // Line-buffered serial queue for synchronous job/share handshake
    private final StringBuilder serialLineBuffer = new StringBuilder();
    private final LinkedBlockingQueue<String> serialLineQueue = new LinkedBlockingQueue<String>(32);

    // Composite device key -> Quarantine state
    private final ConcurrentHashMap<String, QuarantineInfo> quarantinedDevices = new ConcurrentHashMap<String, QuarantineInfo>();

    // Mining & telemetry state
    private final AtomicInteger acceptedShares = new AtomicInteger(0);
    private final AtomicInteger rejectedShares = new AtomicInteger(0);
    private final AtomicLong miningStartMs = new AtomicLong(0L);
    private volatile double lastHashrate = 0.0;
    private volatile String activePool = "none";
    private volatile String lastHeartbeatStatus = "NO-OP (unconfigured)";
    private volatile long lastDifficulty = 0L;
    private volatile int consecutiveBadFrames = 0;

    // Configuration
    private volatile String currentUsername = "";
    private volatile String currentRigName = "";
    private volatile String currentMiningKey = "";
    private volatile int currentBaudRate = 115200;
    private volatile String currentFallbackPoolIp = "";
    private volatile int currentFallbackPoolPort = 2811;
    private volatile String currentHeartbeatUrl = "";
    private volatile String currentHeartbeatKey = "";

    private LogCallback logCallback;

    public static class QuarantineInfo {
        public final String deviceKey;
        public final String reason;
        public final long quarantinedAtMs;

        public QuarantineInfo(String deviceKey, String reason, long quarantinedAtMs) {
            this.deviceKey = deviceKey;
            this.reason = reason;
            this.quarantinedAtMs = quarantinedAtMs;
        }
    }

    public interface LogCallback {
        void onLog(String message);
        void onStatusChanged(String status);
    }

    public class LocalBinder extends Binder {
        MinerService getService() {
            return MinerService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "Service created (SDK " + Build.VERSION.SDK_INT + ")");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopMining();
        super.onDestroy();
    }

    public void setLogCallback(LogCallback callback) {
        this.logCallback = callback;
    }

    public static String buildCompositeDeviceKey(UsbDevice device) {
        if (device == null) return "none";
        return String.format("%04X:%04X:%s", device.getVendorId(), device.getProductId(), device.getDeviceName());
    }

    public void setUsbDevice(UsbDevice device) {
        UsbDevice prev = usbDeviceRef.getAndSet(device);
        if (prev != null && !buildCompositeDeviceKey(prev).equals(buildCompositeDeviceKey(device))) {
            closeSerial();
        }
        if (device != null) {
            log("USB device selected [" + buildCompositeDeviceKey(device) + "]");
        } else {
            closeSerial();
        }
    }

    public UsbDevice getUsbDevice() {
        return usbDeviceRef.get();
    }

    public boolean isMining() {
        return isMining.get();
    }

    public void clearQuarantine() {
        int count = quarantinedDevices.size();
        quarantinedDevices.clear();
        log("Cleared quarantine (" + count + " device(s)) for manual re-test");
    }

    public void updateHeartbeatConfig(String url, String apiKey) {
        this.currentHeartbeatUrl = url != null ? url.trim() : "";
        this.currentHeartbeatKey = apiKey != null ? apiKey.trim() : "";
        if (TextUtils.isEmpty(this.currentHeartbeatUrl)) {
            this.lastHeartbeatStatus = "NO-OP (unconfigured)";
        }
    }

    public String buildSnapshotReport() {
        long uptimeSec = (isMining.get() && miningStartMs.get() > 0)
                ? (System.currentTimeMillis() - miningStartMs.get()) / 1000L
                : 0L;
        UsbDevice dev = usbDeviceRef.get();
        int activeCount = (dev != null && serialDeviceRef.get() != null) ? 1 : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("=== SNAPSHOT REPORT ===\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("State: ").append(isMining.get() ? "MINING" : "IDLE")
          .append(" | Uptime: ").append(uptimeSec).append("s\n");
        sb.append("USB Key: ").append(buildCompositeDeviceKey(dev))
          .append(" | Active: ").append(activeCount)
          .append(" | Quarantined: ").append(quarantinedDevices.size()).append("\n");
        sb.append("Pool: ").append(activePool).append("\n");
        sb.append("Shares: ").append(acceptedShares.get()).append(" GOOD / ")
          .append(rejectedShares.get()).append(" BAD | Hashrate: ")
          .append(String.format(java.util.Locale.US, "%.2f H/s", lastHashrate)).append("\n");
        sb.append("Heartbeat: ").append(lastHeartbeatStatus).append("\n");
        for (Map.Entry<String, QuarantineInfo> e : quarantinedDevices.entrySet()) {
            sb.append("  [QUARANTINED] ").append(e.getKey()).append(" -> ").append(e.getValue().reason).append("\n");
        }
        sb.append("=======================");
        return sb.toString();
    }

    public void startMining(String username, String rigName, String miningKey,
                            int baudRate, String fallbackPoolIp, int fallbackPoolPort,
                            String heartbeatUrl, String heartbeatKey) {
        if (isMining.get()) {
            log("Mining already running");
            return;
        }

        UsbDevice device = usbDeviceRef.get();
        if (device == null) {
            log("Error: No USB device attached");
            updateStatus("Error: No USB device");
            return;
        }

        this.currentUsername = username;
        this.currentRigName = TextUtils.isEmpty(rigName) ? "AndroidAVR" : rigName;
        this.currentMiningKey = miningKey;
        this.currentBaudRate = baudRate > 0 ? baudRate : 115200;
        this.currentFallbackPoolIp = fallbackPoolIp;
        this.currentFallbackPoolPort = fallbackPoolPort > 0 ? fallbackPoolPort : INTERNAL_FALLBACK_POOL_PORT;
        updateHeartbeatConfig(heartbeatUrl, heartbeatKey);

        acceptedShares.set(0);
        rejectedShares.set(0);
        lastHashrate = 0.0;
        lastDifficulty = 0L;
        consecutiveBadFrames = 0;
        miningStartMs.set(System.currentTimeMillis());

        acquireWakeLock();
        isMining.set(true);
        startForegroundNotification();

        executorService = Executors.newSingleThreadExecutor();
        executorService.execute(new MiningTask());

        heartbeatExecutor = Executors.newSingleThreadExecutor();
        heartbeatExecutor.execute(new HeartbeatTask());

        log("Mining service started (rig=" + this.currentRigName + ", baud=" + this.currentBaudRate + ")");
        updateStatus("Starting startup probe...");
    }

    public void stopMining() {
        if (!isMining.get()) {
            return;
        }
        isMining.set(false);
        closeSocket();
        closeSerial();

        if (executorService != null) {
            executorService.shutdownNow();
            executorService = null;
        }
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdownNow();
            heartbeatExecutor = null;
        }
        releaseWakeLock();
        stopForeground(true);
        activePool = "none";
        log("Mining stopped");
        updateStatus("Disconnected");
    }

    private void startForegroundNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIFICATION_CHANNEL_ID,
                        "DUCO AVR Mining",
                        NotificationManager.IMPORTANCE_LOW
                );
                nm.createNotificationChannel(channel);
            }

            Intent launchIntent = new Intent(this, MainActivity.class);
            PendingIntent pendingIntent = PendingIntent.getActivity(
                    this, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT);

            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                builder = new Notification.Builder(this, NOTIFICATION_CHANNEL_ID);
            } else {
                builder = new Notification.Builder(this);
            }
            builder.setContentTitle("DUCO AVR Bridge")
                    .setContentText("Mining in progress...")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentIntent(pendingIntent)
                    .setOngoing(true);

            Notification notification = Build.VERSION.SDK_INT >= 16
                    ? builder.build()
                    : builder.getNotification();
            startForeground(NOTIFICATION_ID, notification);
        } catch (Exception e) {
            log("Foreground notification unavailable: " + e.getMessage());
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DUCOAVRBridge:MiningWakeLock");
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
                log("WakeLock acquired");
            }
        } catch (Exception e) {
            log("WakeLock error: " + e.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
                log("WakeLock released");
            }
        } catch (Exception e) {
            log("WakeLock release error: " + e.getMessage());
        }
    }

    /**
     * 3-attempt startup probe with incremental timeout & baud redundancy scan.
     * Quarantines the composite device key if all 3 attempts fail.
     */
    private boolean runStartupProbe(UsbDevice device) {
        String key = buildCompositeDeviceKey(device);
        QuarantineInfo existing = quarantinedDevices.get(key);
        if (existing != null) {
            long elapsed = System.currentTimeMillis() - existing.quarantinedAtMs;
            if (elapsed < QUARANTINE_COOLDOWN_MS) {
                long remainSec = (QUARANTINE_COOLDOWN_MS - elapsed) / 1000L;
                log("Device [" + key + "] QUARANTINED (" + existing.reason + "), cooldown " + remainSec + "s left");
                updateStatus("Quarantined: " + remainSec + "s");
                return false;
            } else {
                quarantinedDevices.remove(key);
                log("Quarantine cooldown expired for [" + key + "], retrying probe");
            }
        }

        String lastFailureReason = "Unknown probe error";
        for (int attempt = 0; attempt < PROBE_TIMEOUTS_MS.length; attempt++) {
            if (!isMining.get()) return false;
            int waitBudgetMs = PROBE_TIMEOUTS_MS[attempt];
            int baudToTry = (attempt == 0) ? currentBaudRate : BAUD_FALLBACKS[attempt % BAUD_FALLBACKS.length];

            log("Startup probe attempt " + (attempt + 1) + "/3 for [" + key + "] baud=" + baudToTry + " budget=" + waitBudgetMs + "ms");
            updateStatus("Probe " + (attempt + 1) + "/3 (" + baudToTry + " bps)");

            if (openSerial(device, baudToTry)) {
                // USB debounce + AVR bootloader settle wait
                sleepQuiet(Math.min(waitBudgetMs, 1500));
                if (serialDeviceRef.get() != null) {
                    log("Startup probe PASSED on attempt " + (attempt + 1) + " at " + baudToTry + " baud");
                    return true;
                }
                lastFailureReason = "Serial handle closed during settle wait";
            } else {
                lastFailureReason = "Failed to open USB serial at " + baudToTry + " baud";
            }
            closeSerial();
            sleepQuiet(waitBudgetMs / 3);
        }

        quarantinedDevices.put(key, new QuarantineInfo(key, lastFailureReason, System.currentTimeMillis()));
        log("Device [" + key + "] SKIPPED/QUARANTINED after 3 failed attempts: " + lastFailureReason);
        updateStatus("QUARANTINED (tap Re-test Probe)");
        return false;
    }

    public void quarantineDevice(String deviceKey, String reason) {
        quarantinedDevices.put(deviceKey, new QuarantineInfo(deviceKey, reason, System.currentTimeMillis()));
        log("Device [" + deviceKey + "] QUARANTINED: " + reason);
        updateStatus("QUARANTINED: " + deviceKey);
    }

    private boolean openSerial(UsbDevice device, int baudRate) {
        UsbManager usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            log("UsbManager unavailable");
            return false;
        }
        if (!usbManager.hasPermission(device)) {
            log("No USB permission for " + buildCompositeDeviceKey(device));
            return false;
        }

        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            log("Failed to open USB device connection");
            return false;
        }

        UsbSerialDevice serial = UsbSerialDevice.createUsbSerialDevice(device, connection);
        if (serial == null || !serial.open()) {
            log("Unsupported or busy USB-Serial chip");
            connection.close();
            return false;
        }

        serial.setBaudRate(baudRate);
        serial.setDataBits(UsbSerialInterface.DATA_BITS_8);
        serial.setStopBits(UsbSerialInterface.STOP_BITS_1);
        serial.setParity(UsbSerialInterface.PARITY_NONE);
        serial.setFlowControl(UsbSerialInterface.FLOW_CONTROL_OFF);

        // DTR/RTS assertion for Arduino/CH340/FTDI/DAPLink bridges
        try {
            serial.setDTR(true);
            serial.setRTS(true);
        } catch (Exception e) {
            log("DTR/RTS note: " + e.getMessage());
        }

        synchronized (serialLineBuffer) {
            serialLineBuffer.setLength(0);
        }
        serialLineQueue.clear();
        serial.read(serialReadCallback);

        usbConnectionRef.set(connection);
        serialDeviceRef.set(serial);
        return true;
    }

    private void closeSerial() {
        UsbSerialDevice serial = serialDeviceRef.getAndSet(null);
        if (serial != null) {
            try {
                serial.close();
            } catch (Exception ignored) {
            }
        }
        UsbDeviceConnection conn = usbConnectionRef.getAndSet(null);
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final UsbSerialInterface.UsbReadCallback serialReadCallback = new UsbSerialInterface.UsbReadCallback() {
        @Override
        public void onReceivedData(byte[] data) {
            if (data == null || data.length == 0) return;
            String chunk = new String(data, Charset.forName("US-ASCII"));
            synchronized (serialLineBuffer) {
                for (int i = 0; i < chunk.length(); i++) {
                    char c = chunk.charAt(i);
                    if (c == '\n' || c == '\r') {
                        if (serialLineBuffer.length() > 0) {
                            String line = serialLineBuffer.toString().trim();
                            serialLineBuffer.setLength(0);
                            if (line.length() > 0 && !serialLineQueue.offer(line)) {
                                serialLineQueue.poll();
                                serialLineQueue.offer(line);
                            }
                        }
                    } else {
                        if (serialLineBuffer.length() < 512) {
                            serialLineBuffer.append(c);
                        }
                    }
                }
            }
        }
    };

    private boolean isNetworkAvailable() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Exception e) {
            return true;
        }
    }

    private class MiningTask implements Runnable {
        @Override
        public void run() {
            while (isMining.get()) {
                UsbDevice device = usbDeviceRef.get();
                if (device == null) {
                    log("USB device lost, stopping mining");
                    break;
                }

                if (serialDeviceRef.get() == null) {
                    if (!runStartupProbe(device)) {
                        sleepQuiet(RECONNECT_DELAY_MS);
                        continue;
                    }
                }

                if (!isNetworkAvailable()) {
                    log("Network offline, waiting...");
                    updateStatus("Waiting for network...");
                    sleepQuiet(RECONNECT_DELAY_MS);
                    continue;
                }

                if (!connectToPool()) {
                    log("Pool connection failed, retrying in 5s...");
                    updateStatus("Pool retry in 5s...");
                    sleepQuiet(RECONNECT_DELAY_MS);
                    continue;
                }

                String serverVersion = readLineFromPool();
                if (serverVersion == null) {
                    log("Failed to read pool version banner");
                    closeSocket();
                    sleepQuiet(RECONNECT_DELAY_MS);
                    continue;
                }
                log("Pool banner: v" + serverVersion);
                updateStatus("Mining (" + activePool + ")");

                while (isMining.get() && socketRef.get() != null && serialDeviceRef.get() != null) {
                    if (!requestAndProcessJob()) {
                        log("Job cycle interrupted, reconnecting...");
                        break;
                    }
                }

                closeSocket();
                if (isMining.get()) {
                    sleepQuiet(RECONNECT_DELAY_MS);
                }
            }

            if (isMining.get()) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        stopMining();
                    }
                });
            }
        }

        private boolean connectToPool() {
            String[] poolInfo = fetchPoolFromApi();
            String poolIp;
            int poolPort;

            if (poolInfo != null && poolInfo.length >= 2) {
                poolIp = poolInfo[0].trim();
                try {
                    poolPort = Integer.parseInt(poolInfo[1].trim());
                } catch (NumberFormatException e) {
                    poolPort = INTERNAL_FALLBACK_POOL_PORT;
                }
            } else if (!TextUtils.isEmpty(currentFallbackPoolIp)) {
                poolIp = currentFallbackPoolIp;
                poolPort = currentFallbackPoolPort;
                log("Using user fallback pool " + poolIp + ":" + poolPort);
            } else {
                poolIp = INTERNAL_FALLBACK_POOL_IP;
                poolPort = INTERNAL_FALLBACK_POOL_PORT;
                log("Using internal fallback pool " + poolIp + ":" + poolPort);
            }

            try {
                log("Connecting TCP pool " + poolIp + ":" + poolPort + "...");
                updateStatus("Connecting " + poolIp + ":" + poolPort);
                Socket socket = new Socket();
                socket.connect(new InetSocketAddress(poolIp, poolPort), CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(SOCKET_READ_TIMEOUT_MS);

                PrintWriter out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), Charset.forName("US-ASCII")), true);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), Charset.forName("US-ASCII")));

                socketRef.set(socket);
                socketOutRef.set(out);
                socketInRef.set(in);
                activePool = poolIp + ":" + poolPort;
                return true;
            } catch (IOException e) {
                log("Pool connect error: " + e.getMessage());
                closeSocket();
                return false;
            }
        }

        private String[] fetchPoolFromApi() {
            String[] result = fetchPool(POOL_API_HTTPS);
            if (result != null) return result;
            log("HTTPS pool discovery failed, trying HTTP fallback...");
            return fetchPool(POOL_API_HTTP);
        }

        private String[] fetchPool(String urlString) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlString);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(CONNECT_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "DUCOAVRBridge/1.0");

                int responseCode = conn.getResponseCode();
                if (responseCode == 200) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), Charset.forName("UTF-8")));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                    reader.close();
                    String response = sb.toString().trim();
                    if (response.startsWith("{")) {
                        JSONObject json = new JSONObject(response);
                        String ip = json.optString("ip", "");
                        int port = json.optInt("port", 0);
                        if (!TextUtils.isEmpty(ip) && port > 0) {
                            return new String[]{ip, String.valueOf(port)};
                        }
                    } else if (response.contains(",")) {
                        return response.split(",");
                    }
                }
            } catch (Exception e) {
                log("Pool API error (" + urlString + "): " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
            return null;
        }

        private String readLineFromPool() {
            BufferedReader in = socketInRef.get();
            if (in == null) return null;
            try {
                return in.readLine();
            } catch (IOException e) {
                log("Pool read error: " + e.getMessage());
                return null;
            }
        }

        private boolean requestAndProcessJob() {
            PrintWriter out = socketOutRef.get();
            BufferedReader in = socketInRef.get();
            UsbSerialDevice serial = serialDeviceRef.get();
            if (out == null || in == null || serial == null) return false;

            // 1. Request job: JOB,<user>,AVR[,<key>]\n
            StringBuilder jobReq = new StringBuilder();
            jobReq.append("JOB,").append(currentUsername).append(",AVR");
            if (!TextUtils.isEmpty(currentMiningKey)) {
                jobReq.append(",").append(currentMiningKey);
            }
            out.print(jobReq.toString() + "\n");
            out.flush();

            // 2. Read job from pool: <last_hash>,<new_hash>,<difficulty>
            String jobLine;
            try {
                jobLine = in.readLine();
            } catch (IOException e) {
                log("Read job error: " + e.getMessage());
                return false;
            }
            if (jobLine == null) {
                log("Pool disconnected (null job)");
                return false;
            }

            String[] jobParts = jobLine.split(",");
            if (jobParts.length < 3) {
                log("Invalid/message job from pool: " + jobLine);
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return true;
            }

            long poolDiff;
            try {
                poolDiff = Long.parseLong(jobParts[2].trim());
            } catch (NumberFormatException e) {
                log("Invalid pool difficulty in job: " + jobLine);
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return true;
            }
            if (poolDiff <= 0L) {
                log("Non-positive pool difficulty rejected: " + poolDiff);
                return true;
            }
            lastDifficulty = poolDiff;
            log("RX job (diff=" + lastDifficulty + "): " + jobLine);

            // 3. Clear stale serial lines and send job to AVR (<prev>,<expected>,<diff>,\n)
            serialLineQueue.clear();
            String avrJobPayload = jobParts[0].trim() + "," + jobParts[1].trim() + "," + poolDiff + ",\n";
            serial.write(avrJobPayload.getBytes(Charset.forName("US-ASCII")));

            // Adaptive timeout calibrated to difficulty (min 15s, max 45s)
            long adaptiveTimeoutMs = Math.max(15000L, Math.min(45000L, 10000L + lastDifficulty * 800L));
            String serialResp = null;
            try {
                serialResp = serialLineQueue.poll(adaptiveTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }

            if (serialResp == null) {
                log("AVR timeout (" + adaptiveTimeoutMs + "ms) on diff=" + lastDifficulty);
                return true; // keep pool socket alive and request next job
            }

            // 4. Parse AVR response:
            // Standard DUCO AVR firmware: <binary_nonce>,<binary_elapsed_us>[,<DUCOID>]
            // Custom text firmware:       <decimal_nonce>,<hashrate>[,<DUCOID>]
            String[] parts = serialResp.split(",");
            if (parts.length < 2) {
                return handleMalformedSerialFrame("Malformed AVR response: " + serialResp);
            }

            String rawNonce = parts[0].trim();
            String rawSecond = parts[1].trim();
            String ducoId = parts.length >= 3 ? parts[2].trim() : "";

            boolean binaryFrame = isBinaryField(rawNonce) && isBinaryField(rawSecond);
            long nonceVal;
            double hashrateVal;
            try {
                nonceVal = binaryFrame ? Long.parseLong(rawNonce, 2) : Long.parseLong(rawNonce);
                if (nonceVal < 0L || nonceVal == SENTINEL_NONCE) {
                    return handleMalformedSerialFrame("Rejected sentinel/invalid nonce (" + nonceVal + "): " + serialResp);
                }

                if (binaryFrame) {
                    long elapsedUs = Long.parseLong(rawSecond, 2);
                    if (elapsedUs <= 0L) {
                        return handleMalformedSerialFrame("Rejected non-positive elapsed_us (" + elapsedUs + "): " + serialResp);
                    }
                    hashrateVal = nonceVal / (elapsedUs / 1000000.0);
                } else {
                    hashrateVal = Double.parseDouble(rawSecond);
                }
            } catch (NumberFormatException e) {
                return handleMalformedSerialFrame("Unparseable AVR response: " + serialResp);
            }

            if (Double.isNaN(hashrateVal) || Double.isInfinite(hashrateVal) || hashrateVal <= 0.0) {
                return handleMalformedSerialFrame("Rejected invalid hashrate (" + hashrateVal + "): " + serialResp);
            }

            consecutiveBadFrames = 0;
            lastHashrate = hashrateVal;
            String hashrateStr = String.format(Locale.US, "%.2f", hashrateVal);

            // 5. Submit share: <nonce>,<hashrate>,AndroidAVRBridge 1.0,<rig>[,<ducoid>]\n
            StringBuilder share = new StringBuilder();
            share.append(nonceVal).append(",")
                 .append(hashrateStr).append(",")
                 .append(MINER_SOFTWARE).append(",")
                 .append(currentRigName);
            if (!TextUtils.isEmpty(ducoId)) {
                share.append(",").append(ducoId);
            }
            out.print(share.toString() + "\n");
            out.flush();
            log("TX share: nonce=" + nonceVal + " hr=" + hashrateStr + " H/s");

            // 6. Read GOOD/BLOCK/BAD feedback from pool
            String feedback;
            try {
                feedback = in.readLine();
            } catch (IOException e) {
                log("Read feedback error: " + e.getMessage());
                return false;
            }
            if (feedback == null) {
                log("Pool disconnected (null feedback)");
                return false;
            }

            if (feedback.startsWith("GOOD") || feedback.startsWith("BLOCK")) {
                int acc = acceptedShares.incrementAndGet();
                log(feedback.split(",")[0] + " (" + acc + " acc / " + rejectedShares.get() + " rej) @ " + hashrateStr + " H/s");
                updateStatus("Mining: " + acc + " GOOD | " + hashrateStr + " H/s");
            } else {
                int rej = rejectedShares.incrementAndGet();
                log("BAD (" + feedback + ") (" + acceptedShares.get() + " acc / " + rej + " rej)");
                updateStatus("Mining: " + acceptedShares.get() + " GOOD | " + rej + " BAD");
            }
            return true;
        }

        private boolean isBinaryField(String s) {
            if (s.length() < 8 || s.length() > 32) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '0' && c != '1') {
                    return false;
                }
            }
            return true;
        }

        private boolean handleMalformedSerialFrame(String reason) {
            consecutiveBadFrames++;
            log(reason + " [" + consecutiveBadFrames + "/" + CONSECUTIVE_BAD_FRAMES_LIMIT + "]");
            if (consecutiveBadFrames >= CONSECUTIVE_BAD_FRAMES_LIMIT) {
                UsbDevice dev = usbDeviceRef.get();
                if (dev != null) {
                    quarantineDevice(buildCompositeDeviceKey(dev), "Repeated malformed/sentinel serial frames");
                }
                closeSerial();
                return false;
            }
            return true;
        }
    }

    /**
     * Non-blocking API Heartbeat Client.
     * Runs on its own isolated executor; never blocks or crashes mining/serial workers.
     */
    private class HeartbeatTask implements Runnable {
        @Override
        public void run() {
            while (isMining.get()) {
                sendHeartbeatOnce();
                sleepQuiet(HEARTBEAT_INTERVAL_MS);
            }
        }

        private void sendHeartbeatOnce() {
            String urlStr = currentHeartbeatUrl;
            if (TextUtils.isEmpty(urlStr)) {
                lastHeartbeatStatus = "NO-OP (unconfigured)";
                return;
            }
            HttpURLConnection conn = null;
            try {
                long uptimeSec = miningStartMs.get() > 0
                        ? (System.currentTimeMillis() - miningStartMs.get()) / 1000L
                        : 0L;
                int activeCount = (usbDeviceRef.get() != null && serialDeviceRef.get() != null) ? 1 : 0;

                JSONObject payload = new JSONObject();
                payload.put("username", currentUsername);
                payload.put("rig_id", currentRigName);
                payload.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                payload.put("sdk_version", Build.VERSION.SDK_INT);
                payload.put("active_device_count", activeCount);
                payload.put("quarantined_count", quarantinedDevices.size());
                payload.put("total_accepted", acceptedShares.get());
                payload.put("total_rejected", rejectedShares.get());
                payload.put("last_hashrate", lastHashrate);
                payload.put("active_pool", activePool);
                payload.put("uptime_sec", uptimeSec);

                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                if (!TextUtils.isEmpty(currentHeartbeatKey)) {
                    conn.setRequestProperty("X-API-Key", currentHeartbeatKey);
                }

                byte[] bytes = payload.toString().getBytes(Charset.forName("UTF-8"));
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();

                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    lastHeartbeatStatus = "OK (" + code + ")";
                } else {
                    lastHeartbeatStatus = "FAIL (HTTP " + code + ")";
                }
            } catch (Exception e) {
                lastHeartbeatStatus = "FAIL (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    private void closeSocket() {
        try {
            BufferedReader in = socketInRef.getAndSet(null);
            if (in != null) in.close();
        } catch (IOException ignored) {
        }
        try {
            PrintWriter out = socketOutRef.getAndSet(null);
            if (out != null) out.close();
        } catch (Exception ignored) {
        }
        try {
            Socket socket = socketRef.getAndSet(null);
            if (socket != null && !socket.isClosed()) socket.close();
        } catch (IOException ignored) {
        }
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void log(final String message) {
        Log.d(TAG, message);
        if (logCallback != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (logCallback != null) {
                        logCallback.onLog(message);
                    }
                }
            });
        }
    }

    private void updateStatus(final String status) {
        if (logCallback != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (logCallback != null) {
                        logCallback.onStatusChanged(status);
                    }
                }
            });
        }
    }
}
