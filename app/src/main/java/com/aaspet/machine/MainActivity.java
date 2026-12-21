package com.aaspet.machine;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.appcompat.app.AppCompatActivity;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements SerialInputOutputManager.Listener {

    private static final String ACTION_USB_PERMISSION = "com.aaspet.machine.USB_PERMISSION";
    private WebView webView;
    private UsbManager usbManager;
    private UsbSerialPort serialPort;
    private SerialInputOutputManager usbIoManager;
    private final StringBuilder lineBuffer = new StringBuilder();
    private boolean receiverRegistered = false;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                String action = intent.getAction();
                if (ACTION_USB_PERMISSION.equals(action)) {
                    synchronized (this) {
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            connectToEsp32();
                        }
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                    connectToEsp32();
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                    disconnectEsp32();
                    notifyWebConnection(false);
                }
            } catch (Exception ignored) {}
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                connectToEsp32();
            }
        });
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidUSB");
        webView.loadUrl("file:///android_asset/index.html");

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_USB_PERMISSION);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(usbReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Exception ignored) {}
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void sendCommand(String jsonStr) {
            if (serialPort != null && serialPort.isOpen()) {
                try {
                    byte[] data = (jsonStr + "\n").getBytes(StandardCharsets.UTF_8);
                    serialPort.write(data, 200);
                } catch (Exception e) {
                    notifyWebConnection(false);
                }
            } else {
                runOnUiThread(() -> connectToEsp32());
            }
        }

        @JavascriptInterface
        public void reconnect() {
            runOnUiThread(() -> connectToEsp32());
        }
    }

    private void connectToEsp32() {
        try {
            if (usbManager == null) return;
            List<UsbSerialDriver> availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
            if (availableDrivers.isEmpty()) {
                notifyWebConnection(false);
                return;
            }

            UsbSerialDriver driver = availableDrivers.get(0);
            UsbDevice device = driver.getDevice();

            if (!usbManager.hasPermission(device)) {
                Intent permIntent = new Intent(ACTION_USB_PERMISSION);
                permIntent.setPackage(getPackageName());
                int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
                PendingIntent pi = PendingIntent.getBroadcast(this, 0, permIntent, flags);
                usbManager.requestPermission(device, pi);
                return;
            }

            UsbDeviceConnection connection = usbManager.openDevice(device);
            if (connection == null) {
                notifyWebConnection(false);
                return;
            }

            disconnectEsp32();
            serialPort = driver.getPorts().get(0);
            serialPort.open(connection);
            serialPort.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            serialPort.setDTR(true);
            serialPort.setRTS(true);

            usbIoManager = new SerialInputOutputManager(serialPort, this);
            Executors.newSingleThreadExecutor().submit(usbIoManager);

            notifyWebConnection(true);
            new AndroidBridge().sendCommand("{\"cmd\":\"GET_DATA\"}");
        } catch (Exception e) {
            notifyWebConnection(false);
        }
    }

    private void disconnectEsp32() {
        if (usbIoManager != null) {
            try { usbIoManager.stop(); } catch (Exception ignored) {}
            usbIoManager = null;
        }
        if (serialPort != null) {
            try { serialPort.close(); } catch (Exception ignored) {}
            serialPort = null;
        }
    }

    private void notifyWebConnection(boolean connected) {
        if (webView == null) return;
        runOnUiThread(() -> webView.evaluateJavascript("if(window.onUsbState)onUsbState(" + connected + ");", null));
    }

    @Override
    public void onNewData(byte[] data) {
        String chunk = new String(data, StandardCharsets.UTF_8);
        synchronized (lineBuffer) {
            lineBuffer.append(chunk);
            int idx;
            while ((idx = lineBuffer.indexOf("\n")) != -1) {
                String line = lineBuffer.substring(0, idx).trim();
                lineBuffer.delete(0, idx + 1);
                if (!line.isEmpty()) {
                    final String safeJson = line.replace("\\", "\\\\").replace("'", "\\'");
                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onEspMessage)onEspMessage('" + safeJson + "');", null));
                }
            }
        }
    }

    @Override
    public void onRunError(Exception e) {
        notifyWebConnection(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (receiverRegistered) {
            try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        }
        disconnectEsp32();
    }
}
