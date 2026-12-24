package com.lasertag.ar;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.json.JSONObject;

/** Servidor WebSocket generico: pasa los mensajes al JavaScript, donde corre el motor del juego. */
@CapacitorPlugin(name = "WsServer")
public class WsServerPlugin extends Plugin {

    private WebSocketServer server;
    private final Map<Integer, WebSocket> conns = new ConcurrentHashMap<>();
    private final Map<WebSocket, Integer> ids = new ConcurrentHashMap<>();
    private int nextId = 1;

    // Cola de eventos que el JavaScript consulta con poll() (no depende de addListener)
    private final ConcurrentLinkedQueue<String> events = new ConcurrentLinkedQueue<>();

    private void emit(String type, int id, String data) {
        try {
            JSONObject o = new JSONObject();
            o.put("e", type);
            o.put("id", id);
            if (data != null) o.put("d", data);
            events.add(o.toString());
        } catch (Exception e) {
            // ignorar
        }
    }

    // ---- Descubrimiento en la red local (sin escribir IPs) ----
    private static final int DISCOVERY_PORT = 3002;
    private DatagramSocket announceSocket;
    private WifiManager.MulticastLock mcLock;

    private void acquireLock() {
        try {
            if (mcLock == null) {
                WifiManager wm = (WifiManager) getContext().getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    mcLock = wm.createMulticastLock("lasertag");
                    mcLock.setReferenceCounted(false);
                }
            }
            if (mcLock != null && !mcLock.isHeld()) mcLock.acquire();
        } catch (Exception e) {
            // ignorar
        }
    }

    private void releaseLock() {
        try {
            if (mcLock != null && mcLock.isHeld()) mcLock.release();
        } catch (Exception e) {
            // ignorar
        }
    }

    private static String clean(String s) {
        if (s == null) s = "";
        s = s.replace('|', ' ').replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() > 30 ? s.substring(0, 30) : s;
    }

    private void stopAnnounceInternal() {
        try {
            if (announceSocket != null) announceSocket.close();
        } catch (Exception e) {
            // ignorar
        }
        announceSocket = null;
        releaseLock();
    }

    private List<InetAddress> broadcastTargets() {
        List<InetAddress> list = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null && !list.contains(b)) list.add(b);
                }
            }
        } catch (Exception e) {
            // ignorar
        }
        try {
            list.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception e) {
            // ignorar
        }
        return list;
    }

    private void stopServer() {
        try {
            if (server != null) server.stop(500);
        } catch (Exception e) {
            // ignorar
        }
        server = null;
        conns.clear();
        ids.clear();
        events.clear();
        stopAnnounceInternal();
    }

    @PluginMethod
    public void start(final PluginCall call) {
        final int port = call.getInt("port", 3001);
        stopServer();
        try {
            server = new WebSocketServer(new InetSocketAddress(port)) {
                private boolean answered = false;

                @Override
                public void onOpen(WebSocket conn, ClientHandshake handshake) {
                    int id = nextId++;
                    conns.put(id, conn);
                    ids.put(conn, id);
                    emit("o", id, null);
                }

                @Override
                public void onClose(WebSocket conn, int code, String reason, boolean remote) {
                    Integer id = ids.remove(conn);
                    if (id == null) return;
                    conns.remove(id);
                    emit("c", id, null);
                }

                @Override
                public void onMessage(WebSocket conn, String message) {
                    Integer id = ids.get(conn);
                    if (id == null) return;
                    emit("m", id, message);
                }

                @Override
                public void onError(WebSocket conn, Exception ex) {
                    if (conn == null && !answered) {
                        answered = true;
                        call.reject("No se pudo abrir el puerto " + port + ": " + ex.getMessage());
                    }
                }

                @Override
                public void onStart() {
                    if (!answered) {
                        answered = true;
                        call.resolve();
                    }
                }
            };
            server.setReuseAddr(true);
            server.start();
        } catch (Exception e) {
            call.reject("Error al iniciar el servidor: " + e.getMessage());
        }
    }

    /** Devuelve los eventos pendientes (uno por linea, en JSON). */
    @PluginMethod
    public void poll(PluginCall call) {
        StringBuilder sb = new StringBuilder();
        String s;
        int n = 0;
        while (n < 300 && (s = events.poll()) != null) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
            n++;
        }
        JSObject o = new JSObject();
        o.put("events", sb.toString());
        call.resolve(o);
    }

    @PluginMethod
    public void send(PluginCall call) {
        try {
            int id = call.getInt("id", -1);
            String data = call.getString("data");
            WebSocket c = conns.get(id);
            if (c != null && c.isOpen() && data != null) c.send(data);
        } catch (Exception e) {
            // ignorar
        }
        call.resolve();
    }

    @PluginMethod
    public void closeClient(PluginCall call) {
        try {
            int id = call.getInt("id", -1);
            WebSocket c = conns.get(id);
            if (c != null) c.close();
        } catch (Exception e) {
            // ignorar
        }
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        stopServer();
        call.resolve();
    }

    /** El anfitrion responde a quienes buscan partidas en la red. */
    @PluginMethod
    public void startAnnounce(PluginCall call) {
        final String name = clean(call.getString("name"));
        final int port = call.getInt("port", 3001);
        stopAnnounceInternal();
        acquireLock();
        try {
            final DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(DISCOVERY_PORT));
            announceSocket = s;
            final byte[] reply = ("LASERTAG!" + name + "|" + port).getBytes(StandardCharsets.UTF_8);
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[256];
                    while (!s.isClosed()) {
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            String txt = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                            if (txt.startsWith("LASERTAG?")) {
                                s.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
                            }
                        } catch (Exception e) {
                            if (s.isClosed()) break;
                        }
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            call.resolve();
        } catch (Exception e) {
            call.reject("No se pudo anunciar la partida: " + e.getMessage());
        }
    }

    @PluginMethod
    public void stopAnnounce(PluginCall call) {
        stopAnnounceInternal();
        call.resolve();
    }

    /** Busca partidas en la red: devuelve lineas "ip<TAB>puerto<TAB>nombre". */
    @PluginMethod
    public void scan(final PluginCall call) {
        final int timeout = call.getInt("timeoutMs", 2500);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Map<String, String> found = new LinkedHashMap<>();
                DatagramSocket s = null;
                acquireLock();
                try {
                    s = new DatagramSocket();
                    s.setBroadcast(true);
                    s.setSoTimeout(250);
                    List<InetAddress> targets = broadcastTargets();
                    byte[] probe = "LASERTAG?".getBytes(StandardCharsets.UTF_8);
                    byte[] buf = new byte[256];
                    long end = System.currentTimeMillis() + timeout;
                    long nextSend = 0;
                    while (System.currentTimeMillis() < end) {
                        long now = System.currentTimeMillis();
                        if (now >= nextSend) {
                            for (InetAddress a : targets) {
                                try {
                                    s.send(new DatagramPacket(probe, probe.length, a, DISCOVERY_PORT));
                                } catch (Exception e) {
                                    // ignorar
                                }
                            }
                            nextSend = now + 600;
                        }
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            String txt = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                            if (txt.startsWith("LASERTAG!")) {
                                String body = txt.substring(9);
                                int i = body.lastIndexOf('|');
                                if (i > 0) {
                                    String ip = p.getAddress().getHostAddress();
                                    String port = body.substring(i + 1);
                                    String nm = body.substring(0, i);
                                    found.put(ip + ":" + port, ip + "\t" + port + "\t" + nm);
                                }
                            }
                        } catch (SocketTimeoutException e) {
                            // seguir esperando
                        }
                    }
                } catch (Exception e) {
                    // devolver lo encontrado
                } finally {
                    if (s != null) s.close();
                    releaseLock();
                }
                StringBuilder sb = new StringBuilder();
                for (String line : found.values()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
                JSObject o = new JSObject();
                o.put("games", sb.toString());
                call.resolve(o);
            }
        }).start();
    }

    @PluginMethod
    public void getIps(PluginCall call) {
        List<String> list = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) list.add(a.getHostAddress());
                }
            }
        } catch (Exception e) {
            // ignorar
        }
        JSObject o = new JSObject();
        o.put("ips", String.join(",", list));
        call.resolve(o);
    }

    @Override
    protected void handleOnDestroy() {
        stopServer();
    }
}
