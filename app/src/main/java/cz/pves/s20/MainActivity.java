package cz.pves.s20;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Orvibo S20 – vyhledání zásuvek v místní síti (UDP broadcast, port 10000)
 * a jejich zapínání / vypínání. Názvy zásuvek se ukládají podle MAC.
 * Navíc RF 433 MHz vypínače Orvibo ovládané přes bránu AllOne (typ IRDxxx).
 * RF vypínače jsou jen přijímače – zobrazuje se poslední odeslaný příkaz.
 */
public class MainActivity extends Activity {

    private static final int PORT = 10000;
    private static final int REFRESH_MS = 10000;

    private static final int C_BG = Color.rgb(32, 32, 32);
    private static final int C_ROW = Color.rgb(45, 45, 45);
    private static final int C_ON = Color.rgb(46, 160, 67);
    private static final int C_OFF = Color.rgb(90, 90, 90);
    private static final int C_NA = Color.rgb(200, 120, 0);
    private static final int C_BLUE = Color.rgb(0, 120, 215);

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private DatagramSocket sock;
    private WifiManager.MulticastLock lock;
    private SharedPreferences prefs;

    private LinearLayout list;
    private LinearLayout plugList;
    private LinearLayout rfList;
    private TextView info;
    private Button scanBtn;
    private boolean scanning = false;
    private boolean firstScanDone = false;

    /** Řádek se zásuvkou – používá se jen na UI vlákně. */
    private static class Plug {
        String mac;
        String ip;
        Boolean on;          // null = neodpovídá
        boolean busy;
        TextView name;
        TextView detail;
        Button toggle;
    }

    private final Map<String, Plug> plugs = new LinkedHashMap<>();

    /** RF vypínač přes AllOne – používá se jen na UI vlákně. */
    private static class Rf {
        String rfid, name, gw, key = "2A00";
        Boolean on;
        boolean busy;
        View row;
        TextView label;
        Button zap, vyp;
    }

    private final List<Rf> rfs = new ArrayList<>();
    private final Map<String, String> gateways = new LinkedHashMap<>();      // MAC brány -> IP (UI vlákno)
    private final Map<String, String> devTypes = new ConcurrentHashMap<>();  // MAC -> typ (síťové vlákno)

    // ------------------------------------------------------------------ UI

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Zásuvky S20");
        prefs = getSharedPreferences("nazvy", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(12), dp(12), dp(12), dp(12));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        scanBtn = new Button(this);
        scanBtn.setText("Prohledat síť");
        scanBtn.setTextColor(Color.WHITE);
        scanBtn.setAllCaps(false);
        scanBtn.setBackground(rounded(C_BLUE));
        scanBtn.setPadding(dp(16), 0, dp(16), 0);
        scanBtn.setOnClickListener(v -> scan());
        top.addView(scanBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));

        Button addBtn = new Button(this);
        addBtn.setText("+ Vypínač");
        addBtn.setTextColor(Color.WHITE);
        addBtn.setAllCaps(false);
        addBtn.setBackground(rounded(Color.rgb(60, 60, 60)));
        addBtn.setPadding(dp(12), 0, dp(12), 0);
        addBtn.setOnClickListener(v -> addRfDialog());
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        alp.setMargins(dp(8), 0, 0, 0);
        top.addView(addBtn, alp);

        info = new TextView(this);
        info.setTextColor(Color.LTGRAY);
        info.setTextSize(13);
        info.setPadding(dp(12), 0, 0, 0);
        top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(top);

        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(8), 0, 0);
        list.addView(header("Zásuvky S20"));
        plugList = new LinearLayout(this);
        plugList.setOrientation(LinearLayout.VERTICAL);
        list.addView(plugList);
        list.addView(header("Vypínače (přes AllOne)"));
        rfList = new LinearLayout(this);
        rfList.setOrientation(LinearLayout.VERTICAL);
        list.addView(rfList);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        loadRfs();

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            lock = wm.createMulticastLock("s20");
            lock.setReferenceCounted(false);
        }

        net.execute(() -> {
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.setBroadcast(true);
                s.bind(new InetSocketAddress(PORT));
                s.setSoTimeout(200);
                sock = s;
            } catch (Exception e) {
                ui.post(() -> info.setText("Nelze otevřít UDP port 10000: " + e.getMessage()));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (lock != null) lock.acquire();
        if (!firstScanDone) {
            firstScanDone = true;
            scan();
        } else {
            refreshAll();
        }
        ui.postDelayed(refresher, REFRESH_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresher);
        if (lock != null && lock.isHeld()) lock.release();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.execute(() -> { if (sock != null) sock.close(); });
        net.shutdown();
    }

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            if (!scanning) refreshAll();
            ui.postDelayed(this, REFRESH_MS);
        }
    };

    private void addRow(Plug p) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(10), dp(10));
        row.setBackground(rounded(C_ROW));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(6), 0, 0);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        p.name = new TextView(this);
        p.name.setTextColor(Color.WHITE);
        p.name.setTextSize(17);
        p.name.setTypeface(Typeface.DEFAULT_BOLD);
        p.detail = new TextView(this);
        p.detail.setTextColor(Color.GRAY);
        p.detail.setTextSize(12);
        texts.addView(p.name);
        texts.addView(p.detail);
        texts.setOnLongClickListener(v -> { rename(p); return true; });
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button edit = new Button(this);
        edit.setText("✎");
        edit.setTextSize(18);
        edit.setTextColor(Color.WHITE);
        edit.setBackground(rounded(Color.rgb(60, 60, 60)));
        edit.setOnClickListener(v -> rename(p));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(48), dp(48));
        elp.setMargins(dp(6), 0, dp(8), 0);
        row.addView(edit, elp);

        p.toggle = new Button(this);
        p.toggle.setTextColor(Color.WHITE);
        p.toggle.setTypeface(Typeface.DEFAULT_BOLD);
        p.toggle.setOnClickListener(v -> toggle(p));
        row.addView(p.toggle, new LinearLayout.LayoutParams(dp(130), dp(56)));

        plugList.addView(row, rlp);
        updateRow(p);
    }

    private void updateRow(Plug p) {
        p.name.setText(displayName(p.mac));
        p.detail.setText(prettyMac(p.mac) + "   " + (p.ip != null ? p.ip : ""));
        int c;
        String t;
        if (p.on == null) { c = C_NA; t = "NEODPOVÍDÁ"; }
        else if (p.on) { c = C_ON; t = "ZAPNUTO"; }
        else { c = C_OFF; t = "VYPNUTO"; }
        if (p.busy) t = "…";
        p.toggle.setBackground(rounded(c));
        p.toggle.setText(t);
        p.toggle.setEnabled(!p.busy);
    }

    private void rename(Plug p) {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        et.setText(prefs.getString(p.mac, ""));
        et.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("Název zásuvky " + prettyMac(p.mac))
                .setView(et)
                .setPositiveButton("Uložit", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (n.isEmpty()) prefs.edit().remove(p.mac).apply();
                    else prefs.edit().putString(p.mac, n).apply();
                    updateRow(p);
                })
                .setNegativeButton("Zrušit", null)
                .show();
    }

    private String displayName(String mac) {
        String n = prefs.getString(mac, null);
        return (n != null && !n.isEmpty()) ? n : "Zásuvka " + mac.substring(6);
    }

    // ------------------------------------------------------------- akce

    private void scan() {
        if (scanning) return;
        scanning = true;
        scanBtn.setEnabled(false);
        info.setText("Hledám zásuvky…");
        final List<InetAddress> targets = broadcastTargets();

        net.execute(() -> {
            Map<String, String> all = discover(targets);
            Map<String, String> found = new LinkedHashMap<>();
            Map<String, String> gws = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : all.entrySet()) {
                String t = devTypes.get(e.getKey());
                if (t != null && t.startsWith("IRD")) gws.put(e.getKey(), e.getValue());
                else found.put(e.getKey(), e.getValue());
            }
            Map<String, Boolean> states = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : found.entrySet()) {
                states.put(e.getKey(), queryState(e.getValue(), e.getKey()));
            }
            ui.post(() -> {
                gateways.putAll(gws);
                seedRfs();
                for (Map.Entry<String, String> e : found.entrySet()) {
                    Plug p = plugs.get(e.getKey());
                    if (p == null) {
                        p = new Plug();
                        p.mac = e.getKey();
                        plugs.put(p.mac, p);
                        p.ip = e.getValue();
                        p.on = states.get(p.mac);
                        addRow(p);
                    } else {
                        p.ip = e.getValue();
                        p.on = states.get(p.mac);
                        updateRow(p);
                    }
                }
                String cas = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
                info.setText(found.isEmpty()
                        ? "Žádná zásuvka nenalezena (" + cas + ") – jste ve stejné Wi-Fi?"
                        : "Zásuvek: " + found.size() + ", brána AllOne: " + (gateways.isEmpty() ? "ne" : "ano") + "  (" + cas + ")");
                scanning = false;
                scanBtn.setEnabled(true);
            });
        });
    }

    private void refreshAll() {
        for (Plug p : plugs.values()) {
            if (p.busy || p.ip == null) continue;
            final String ip = p.ip, mac = p.mac;
            net.execute(() -> {
                Boolean st = queryState(ip, mac);
                ui.post(() -> {
                    Plug q = plugs.get(mac);
                    if (q != null && !q.busy) { q.on = st; updateRow(q); }
                });
            });
        }
    }

    private void toggle(Plug p) {
        if (p.busy || p.ip == null) return;
        final boolean zap = !(p.on != null && p.on);
        final String ip = p.ip, mac = p.mac;
        p.busy = true;
        updateRow(p);
        net.execute(() -> {
            try {
                InetAddress a = InetAddress.getByName(ip);
                send(subscribePkt(mac), a);
                sleep(150);
                send(powerPkt(mac, zap), a);
                sleep(400);
            } catch (Exception ignored) { }
            Boolean st = queryState(ip, mac);
            ui.post(() -> {
                p.busy = false;
                p.on = st;
                updateRow(p);
            });
        });
    }

    // ------------------------------------------------------- RF vypínače

    private TextView header(String t) {
        TextView h = new TextView(this);
        h.setText(t);
        h.setTextColor(Color.rgb(120, 170, 255));
        h.setTextSize(14);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(dp(2), dp(14), 0, dp(2));
        return h;
    }

    private void loadRfs() {
        String js = prefs.getString("__vypinace", null);
        if (js == null) return;
        try {
            JSONArray a = new JSONArray(js);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Rf r = new Rf();
                r.rfid = o.getString("rfid");
                r.name = o.optString("name", "Vypínač");
                r.gw = o.optString("gw", "");
                r.key = o.optString("key", "2A00");
                if (o.has("on") && !o.isNull("on")) r.on = o.getBoolean("on");
                rfs.add(r);
                addRfRow(r);
            }
        } catch (Exception ignored) { }
    }

    private void saveRfs() {
        try {
            JSONArray a = new JSONArray();
            for (Rf r : rfs) {
                JSONObject o = new JSONObject();
                o.put("rfid", r.rfid);
                o.put("name", r.name);
                o.put("gw", r.gw == null ? "" : r.gw);
                o.put("key", r.key);
                o.put("on", r.on == null ? JSONObject.NULL : r.on);
                a.put(o);
            }
            prefs.edit().putString("__vypinace", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    /** První spuštění: předvyplnit už spárované vypínače 1A2B01 a 1A2B02. */
    private void seedRfs() {
        if (prefs.contains("__vypinace") || gateways.isEmpty() || !rfs.isEmpty()) return;
        String gw = gateways.keySet().iterator().next();
        for (int i = 1; i <= 2; i++) {
            Rf r = new Rf();
            r.rfid = "1A2B0" + i;
            r.name = "Vypínač " + i;
            r.gw = gw;
            rfs.add(r);
            addRfRow(r);
        }
        saveRfs();
    }

    private String nextRfid() {
        int max = 0x1A2B00;
        for (Rf r : rfs) {
            try { max = Math.max(max, Integer.parseInt(r.rfid, 16)); } catch (Exception ignored) { }
        }
        return String.format("%06X", max + 1);
    }

    private void addRfRow(Rf r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(10), dp(10));
        row.setBackground(rounded(C_ROW));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(6), 0, 0);

        r.label = new TextView(this);
        r.label.setTextColor(Color.WHITE);
        r.label.setTextSize(15);
        r.label.setOnLongClickListener(v -> { rfMenu(r); return true; });
        row.addView(r.label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button edit = new Button(this);
        edit.setText("\u270E");
        edit.setTextSize(18);
        edit.setTextColor(Color.WHITE);
        edit.setBackground(rounded(Color.rgb(60, 60, 60)));
        edit.setOnClickListener(v -> rfMenu(r));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(44), dp(48));
        elp.setMargins(dp(4), 0, dp(6), 0);
        row.addView(edit, elp);

        r.zap = new Button(this);
        r.zap.setText("ZAP");
        r.zap.setTextColor(Color.WHITE);
        r.zap.setTypeface(Typeface.DEFAULT_BOLD);
        r.zap.setOnClickListener(v -> rfSend(r, true));
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(dp(70), dp(52));
        zlp.setMargins(0, 0, dp(6), 0);
        row.addView(r.zap, zlp);

        r.vyp = new Button(this);
        r.vyp.setText("VYP");
        r.vyp.setTextColor(Color.WHITE);
        r.vyp.setTypeface(Typeface.DEFAULT_BOLD);
        r.vyp.setOnClickListener(v -> rfSend(r, false));
        row.addView(r.vyp, new LinearLayout.LayoutParams(dp(70), dp(52)));

        r.row = row;
        rfList.addView(row, rlp);
        updateRf(r);
    }

    private void updateRf(Rf r) {
        String st = r.on == null ? "?" : (r.on ? "ZAP" : "VYP");
        r.label.setText(r.name + "\nRF " + r.rfid + " · naposledy: " + st);
        r.zap.setBackground(rounded(Boolean.TRUE.equals(r.on) ? C_ON : Color.rgb(70, 70, 70)));
        r.vyp.setBackground(rounded(Boolean.FALSE.equals(r.on) ? Color.rgb(110, 110, 110) : Color.rgb(70, 70, 70)));
        r.zap.setEnabled(!r.busy);
        r.vyp.setEnabled(!r.busy);
    }

    private void rfSend(Rf r, boolean zap) {
        if (r.busy) return;
        String gw = (r.gw != null && gateways.containsKey(r.gw)) ? r.gw
                : (gateways.isEmpty() ? null : gateways.keySet().iterator().next());
        if (gw == null) {
            info.setText("Brána AllOne nenalezena – Prohledat síť");
            return;
        }
        if (r.gw == null || r.gw.isEmpty()) r.gw = gw;
        final String ip = gateways.get(gw), gmac = gw, rfid = r.rfid, key = r.key;
        r.busy = true;
        r.on = zap;
        updateRf(r);
        net.execute(() -> {
            boolean ok = false;
            try {
                InetAddress a = InetAddress.getByName(ip);
                drain();
                send(subscribePkt(gmac), a);
                sleep(150);
                send(rfPkt(gmac, rfid, key, zap), a);
                long end = System.currentTimeMillis() + 800;
                while (System.currentTimeMillis() < end && !ok) {
                    DatagramPacket pk = receive();
                    if (pk == null) continue;
                    byte[] d = pk.getData();
                    if (pk.getLength() >= 6 && d[4] == 0x64 && d[5] == 0x63
                            && pk.getAddress().getHostAddress().equals(ip)) ok = true;
                }
            } catch (Exception ignored) { }
            final boolean potvrzeno = ok;
            ui.post(() -> {
                r.busy = false;
                updateRf(r);
                saveRfs();
                if (!potvrzeno) info.setText("Brána nepotvrdila příkaz pro " + r.name);
            });
        });
    }

    private void rfMenu(Rf r) {
        new AlertDialog.Builder(this)
                .setTitle(r.name + " (RF " + r.rfid + ")")
                .setItems(new String[]{"Přejmenovat", "Spárovat znovu", "Smazat"}, (d, which) -> {
                    if (which == 0) renameRf(r);
                    else if (which == 1) pairRf(r);
                    else {
                        new AlertDialog.Builder(this)
                                .setMessage("Smazat '" + r.name + "' ze seznamu? (Vypínač si kód pamatuje dál.)")
                                .setPositiveButton("Smazat", (dd, w) -> {
                                    rfs.remove(r);
                                    rfList.removeView(r.row);
                                    saveRfs();
                                })
                                .setNegativeButton("Zrušit", null)
                                .show();
                    }
                })
                .show();
    }

    private void renameRf(Rf r) {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        et.setText(r.name);
        et.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("Název vypínače")
                .setView(et)
                .setPositiveButton("Uložit", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (!n.isEmpty()) { r.name = n; updateRf(r); saveRfs(); }
                })
                .setNegativeButton("Zrušit", null)
                .show();
    }

    private void pairRf(Rf r) {
        new AlertDialog.Builder(this)
                .setTitle("Spárovat " + r.name)
                .setMessage("Podržte tlačítko na vypínači, až pípne, a pak klepněte na Spárovat.\nPošle se kód RF " + r.rfid + ".")
                .setPositiveButton("Spárovat", (d, w) -> rfSend(r, true))
                .setNegativeButton("Zrušit", null)
                .show();
    }

    private void addRfDialog() {
        if (gateways.isEmpty()) {
            info.setText("Brána AllOne zatím nenalezena – nejdřív Prohledat síť");
            return;
        }
        final String rfid = nextRfid();
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        et.setText("Vypínač " + (rfs.size() + 1));
        et.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("Nový vypínač (RF " + rfid + ")")
                .setView(et)
                .setPositiveButton("Přidat", (d, w) -> {
                    Rf r = new Rf();
                    r.rfid = rfid;
                    String n = et.getText().toString().trim();
                    r.name = n.isEmpty() ? "Vypínač" : n;
                    r.gw = gateways.keySet().iterator().next();
                    rfs.add(r);
                    addRfRow(r);
                    saveRfs();
                    pairRf(r);
                })
                .setNegativeButton("Zrušit", null)
                .show();
    }

    private static byte[] rfPkt(String gwMac, String rfid, String key, boolean on) {
        java.util.Random rnd = new java.util.Random();
        return concat(new byte[]{0x68, 0x64, 0x00, 0x1E, 0x64, 0x63}, hexToBytes(gwMac), PAD,
                new byte[]{0, 0, 0, 0, (byte) rnd.nextInt(256), (byte) rnd.nextInt(256), (byte) (on ? 1 : 0)},
                hexToBytes(key), hexToBytes(rfid));
    }

    // ------------------------------------------------------- protokol S20

    private static final byte[] PAD = {0x20, 0x20, 0x20, 0x20, 0x20, 0x20};

    private static byte[] subscribePkt(String mac) {
        byte[] m = hexToBytes(mac);
        byte[] r = new byte[6];
        for (int i = 0; i < 6; i++) r[i] = m[5 - i];
        return concat(new byte[]{0x68, 0x64, 0x00, 0x1E, 0x63, 0x6C}, m, PAD, r, PAD);
    }

    private static byte[] powerPkt(String mac, boolean on) {
        return concat(new byte[]{0x68, 0x64, 0x00, 0x17, 0x64, 0x63}, hexToBytes(mac), PAD,
                new byte[]{0, 0, 0, 0, (byte) (on ? 1 : 0)});
    }

    private static final byte[] DISCOVERY = {0x68, 0x64, 0x00, 0x06, 0x71, 0x61};

    /** Běží na síťovém vlákně. Vrací MAC -> IP. */
    private Map<String, String> discover(List<InetAddress> targets) {
        Map<String, String> found = new LinkedHashMap<>();
        if (sock == null) return found;
        drain();
        for (int round = 0; round < 3; round++) {
            for (InetAddress t : targets) send(DISCOVERY, t);
            long end = System.currentTimeMillis() + 1000;
            while (System.currentTimeMillis() < end) {
                DatagramPacket pk = receive();
                if (pk == null) continue;
                byte[] d = pk.getData();
                int len = pk.getLength();
                if (len >= 13 && d[0] == 0x68 && d[1] == 0x64 && d[4] == 0x71 && d[5] == 0x61) {
                    String mac = bytesToHex(d, 7, 6);
                    found.put(mac, pk.getAddress().getHostAddress());
                    if (len >= 37) devTypes.put(mac, new String(d, 31, 6, java.nio.charset.StandardCharsets.US_ASCII));
                }
            }
        }
        return found;
    }

    /** Běží na síťovém vlákně. true/false = stav, null = neodpovídá. */
    private Boolean queryState(String ip, String mac) {
        if (sock == null || ip == null) return null;
        try {
            InetAddress a = InetAddress.getByName(ip);
            byte[] sub = subscribePkt(mac);
            for (int i = 0; i < 2; i++) {
                drain();
                send(sub, a);
                long end = System.currentTimeMillis() + 700;
                while (System.currentTimeMillis() < end) {
                    DatagramPacket pk = receive();
                    if (pk == null) continue;
                    byte[] d = pk.getData();
                    int len = pk.getLength();
                    if (pk.getAddress().getHostAddress().equals(ip) && len >= 13
                            && d[4] == 0x63 && d[5] == 0x6C && bytesToHex(d, 6, 6).equals(mac)) {
                        return d[len - 1] == 1;
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void send(byte[] data, InetAddress to) {
        try { sock.send(new DatagramPacket(data, data.length, to, PORT)); } catch (Exception ignored) { }
    }

    private DatagramPacket receive() {
        byte[] buf = new byte[256];
        DatagramPacket pk = new DatagramPacket(buf, buf.length);
        try { sock.receive(pk); return pk; }
        catch (SocketTimeoutException e) { return null; }
        catch (Exception e) { sleep(50); return null; }
    }

    private void drain() {
        try {
            sock.setSoTimeout(1);
            while (receive() != null) { /* zahodit staré odpovědi */ }
        } catch (Exception ignored) {
        } finally {
            try { sock.setSoTimeout(200); } catch (Exception ignored) { }
        }
    }

    /** 255.255.255.255 + broadcast aktuální Wi-Fi sítě. */
    private List<InetAddress> broadcastTargets() {
        List<InetAddress> l = new ArrayList<>();
        try { l.add(InetAddress.getByName("255.255.255.255")); } catch (Exception ignored) { }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            DhcpInfo dh = wm != null ? wm.getDhcpInfo() : null;
            if (dh != null && dh.ipAddress != 0) {
                int mask = dh.netmask != 0 ? dh.netmask : 0x00FFFFFF; // little-endian, výchozí /24
                int bc = (dh.ipAddress & mask) | ~mask;
                byte[] q = new byte[4];
                for (int k = 0; k < 4; k++) q[k] = (byte) ((bc >> (k * 8)) & 0xFF);
                l.add(InetAddress.getByAddress(q));
            }
        } catch (Exception ignored) { }
        return l;
    }

    // ------------------------------------------------------------ pomocné

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static String bytesToHex(byte[] d, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len; i++) sb.append(String.format("%02X", d[i] & 0xFF));
        return sb.toString();
    }

    private static String prettyMac(String mac) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mac.length(); i += 2) {
            if (i > 0) sb.append(':');
            sb.append(mac, i, i + 2);
        }
        return sb.toString();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private GradientDrawable rounded(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(10));
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
