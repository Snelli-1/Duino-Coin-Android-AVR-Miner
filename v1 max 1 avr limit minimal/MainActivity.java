package com.duco.avrbridge;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.felhr.usbserial.UsbSerialDevice;

import java.util.HashMap;

public class MainActivity extends Activity implements MinerService.LogCallback {

    private static final String TAG = "DUCOAVRBridge_Main";
    private static final String ACTION_USB_PERMISSION = "com.duco.avrbridge.USB_PERMISSION";

    private EditText etUsername;
    private EditText etRigName;
    private EditText etMiningKey;
    private EditText etBaudRate;
    private EditText etPoolIp;
    private EditText etPoolPort;
    private EditText etHeartbeatUrl;
    private EditText etHeartbeatKey;
    private Button btnConnectUsb;
    private Button btnStartMining;
    private Button btnClearLog;
    private Button btnSnapshot;
    private Button btnRetestProbe;
    private TextView tvStatus;
    private TextView tvLog;

    private UsbManager usbManager;
    private UsbDevice selectedDevice;
    private MinerService minerService;
    private boolean bound = false;

    private SharedPreferences prefs;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            MinerService.LocalBinder binder = (MinerService.LocalBinder) service;
            minerService = binder.getService();
            minerService.setLogCallback(MainActivity.this);
            bound = true;
            updateUiFromService();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            if (minerService != null) {
                minerService.setLogCallback(null);
            }
            minerService = null;
            bound = false;
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                synchronized (this) {
                    UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        if (device != null) {
                            selectedDevice = device;
                            log("USB permission granted: " + MinerService.buildCompositeDeviceKey(device));
                            if (minerService != null) {
                                minerService.setUsbDevice(device);
                            }
                            updateButtons();
                        }
                    } else {
                        log("USB permission denied");
                        Toast.makeText(MainActivity.this, "USB permission denied", Toast.LENGTH_SHORT).show();
                    }
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device != null && selectedDevice != null
                        && MinerService.buildCompositeDeviceKey(device).equals(MinerService.buildCompositeDeviceKey(selectedDevice))) {
                    log("USB device detached");
                    selectedDevice = null;
                    if (minerService != null) {
                        minerService.setUsbDevice(null);
                        if (minerService.isMining()) {
                            minerService.stopMining();
                        }
                    }
                    updateButtons();
                    setStatus(getString(R.string.status_disconnected));
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = PreferenceManager.getDefaultSharedPreferences(this);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        initViews();
        loadSettings();
        setupListeners();
        registerUsbReceiver();

        Intent serviceIntent = new Intent(this, MinerService.class);
        startService(serviceIntent);
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE);

        handleUsbIntent(getIntent());
        log("Ready on " + Build.MANUFACTURER + " " + Build.MODEL + " (API " + Build.VERSION.SDK_INT + ")");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleUsbIntent(intent);
    }

    private void handleUsbIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device != null) {
                selectedDevice = device;
                log("USB attached: " + MinerService.buildCompositeDeviceKey(device));
                if (minerService != null) {
                    minerService.setUsbDevice(device);
                }
                updateButtons();
            }
        }
    }

    private void initViews() {
        etUsername = (EditText) findViewById(R.id.et_username);
        etRigName = (EditText) findViewById(R.id.et_rig_name);
        etMiningKey = (EditText) findViewById(R.id.et_mining_key);
        etBaudRate = (EditText) findViewById(R.id.et_baud_rate);
        etPoolIp = (EditText) findViewById(R.id.et_pool_ip);
        etPoolPort = (EditText) findViewById(R.id.et_pool_port);
        etHeartbeatUrl = (EditText) findViewById(R.id.et_heartbeat_url);
        etHeartbeatKey = (EditText) findViewById(R.id.et_heartbeat_key);
        btnConnectUsb = (Button) findViewById(R.id.btn_connect_usb);
        btnStartMining = (Button) findViewById(R.id.btn_start_mining);
        btnClearLog = (Button) findViewById(R.id.btn_clear_log);
        btnSnapshot = (Button) findViewById(R.id.btn_snapshot);
        btnRetestProbe = (Button) findViewById(R.id.btn_retest_probe);
        tvStatus = (TextView) findViewById(R.id.tv_status);
        tvLog = (TextView) findViewById(R.id.tv_log);
    }

    private void setupListeners() {
        btnConnectUsb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                findAndConnectUsb();
            }
        });

        btnStartMining.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleMining();
            }
        });

        btnClearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tvLog.setText("");
            }
        });

        btnSnapshot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (minerService != null) {
                    log("\n" + minerService.buildSnapshotReport());
                } else {
                    log("Service not bound");
                }
            }
        });

        btnRetestProbe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (minerService != null) {
                    minerService.clearQuarantine();
                    Toast.makeText(MainActivity.this, "Quarantine cleared for re-test", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private void registerUsbReceiver() {
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        registerReceiver(usbReceiver, filter);
    }

    private void findAndConnectUsb() {
        if (usbManager == null) {
            log("USB manager unavailable");
            return;
        }

        HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();
        if (deviceList.isEmpty()) {
            log("No USB devices found");
            Toast.makeText(this, "No USB devices found", Toast.LENGTH_SHORT).show();
            return;
        }

        UsbDevice device = null;
        for (UsbDevice candidate : deviceList.values()) {
            if (UsbSerialDevice.isSupported(candidate)) {
                device = candidate;
                break;
            }
        }
        if (device == null) {
            device = deviceList.values().iterator().next();
        }
        if (usbManager.hasPermission(device)) {
            selectedDevice = device;
            log("USB connected: " + MinerService.buildCompositeDeviceKey(device));
            if (minerService != null) {
                minerService.setUsbDevice(device);
            }
            updateButtons();
        } else {
            PendingIntent permissionIntent = PendingIntent.getBroadcast(
                    this, 0, new Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_UPDATE_CURRENT);
            usbManager.requestPermission(device, permissionIntent);
            log("Requested USB permission for " + MinerService.buildCompositeDeviceKey(device));
        }
    }

    private void toggleMining() {
        if (minerService == null) {
            Toast.makeText(this, "Service not ready", Toast.LENGTH_SHORT).show();
            return;
        }

        if (minerService.isMining()) {
            minerService.stopMining();
            updateButtons();
        } else {
            String username = etUsername.getText().toString().trim();
            if (TextUtils.isEmpty(username)) {
                Toast.makeText(this, "Enter DUCO username", Toast.LENGTH_SHORT).show();
                return;
            }
            if (selectedDevice == null) {
                Toast.makeText(this, "Connect USB device first", Toast.LENGTH_SHORT).show();
                return;
            }

            saveSettings();

            String rigName = etRigName.getText().toString().trim();
            String miningKey = etMiningKey.getText().toString().trim();
            int baudRate = 115200;
            try {
                baudRate = Integer.parseInt(etBaudRate.getText().toString().trim());
            } catch (NumberFormatException ignored) {
            }
            String poolIp = etPoolIp.getText().toString().trim();
            int poolPort = 2811;
            try {
                String portStr = etPoolPort.getText().toString().trim();
                if (!TextUtils.isEmpty(portStr)) {
                    poolPort = Integer.parseInt(portStr);
                }
            } catch (NumberFormatException ignored) {
            }
            String hbUrl = etHeartbeatUrl.getText().toString().trim();
            String hbKey = etHeartbeatKey.getText().toString().trim();

            minerService.setUsbDevice(selectedDevice);
            minerService.startMining(username, rigName, miningKey, baudRate, poolIp, poolPort, hbUrl, hbKey);
            updateButtons();
        }
    }

    private void saveSettings() {
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString("username", etUsername.getText().toString().trim());
        editor.putString("rig_name", etRigName.getText().toString().trim());
        editor.putString("mining_key", etMiningKey.getText().toString().trim());
        editor.putString("baud_rate", etBaudRate.getText().toString().trim());
        editor.putString("pool_ip", etPoolIp.getText().toString().trim());
        editor.putString("pool_port", etPoolPort.getText().toString().trim());
        editor.putString("heartbeat_url", etHeartbeatUrl.getText().toString().trim());
        editor.putString("heartbeat_key", etHeartbeatKey.getText().toString().trim());
        editor.apply();
    }

    private void loadSettings() {
        etUsername.setText(prefs.getString("username", ""));
        etRigName.setText(prefs.getString("rig_name", "AndroidAVR"));
        etMiningKey.setText(prefs.getString("mining_key", ""));
        etBaudRate.setText(prefs.getString("baud_rate", "115200"));
        etPoolIp.setText(prefs.getString("pool_ip", ""));
        etPoolPort.setText(prefs.getString("pool_port", "2811"));
        etHeartbeatUrl.setText(prefs.getString("heartbeat_url", ""));
        etHeartbeatKey.setText(prefs.getString("heartbeat_key", ""));
    }

    private void updateButtons() {
        boolean usbReady = (selectedDevice != null);
        btnConnectUsb.setEnabled(!usbReady);
        btnConnectUsb.setText(usbReady ? getString(R.string.usb_connected) : getString(R.string.connect_usb));

        if (minerService != null && minerService.isMining()) {
            btnStartMining.setText(getString(R.string.stop_mining));
            btnStartMining.setEnabled(true);
        } else {
            btnStartMining.setText(getString(R.string.start_mining));
            btnStartMining.setEnabled(usbReady);
        }
    }

    private void updateUiFromService() {
        if (minerService != null) {
            if (minerService.getUsbDevice() != null) {
                selectedDevice = minerService.getUsbDevice();
            }
            updateButtons();
        }
    }

    @Override
    public void onLog(String message) {
        log(message);
    }

    @Override
    public void onStatusChanged(String status) {
        setStatus(status);
        updateButtons();
    }

    public void log(final String message) {
        final String timestamp = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(new java.util.Date());
        final String logLine = "[" + timestamp + "] " + message + "\n";
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                tvLog.append(logLine);
                int offset = tvLog.getLineCount() * tvLog.getLineHeight();
                if (offset > tvLog.getHeight()) {
                    tvLog.scrollTo(0, offset - tvLog.getHeight());
                }
            }
        });
        Log.d(TAG, message);
    }

    public void setStatus(final String status) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                tvStatus.setText(status);
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            unregisterReceiver(usbReceiver);
        } catch (Exception ignored) {
        }
        if (bound) {
            if (minerService != null) {
                minerService.setLogCallback(null);
            }
            unbindService(serviceConnection);
            bound = false;
        }
    }
}
