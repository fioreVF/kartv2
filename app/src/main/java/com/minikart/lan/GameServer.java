package com.minikart.lan;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;

/** Server HTTP + WebSocket minimale (solo JDK) per Mini Kart LAN. Stessa logica di server.js. */
public class GameServer {
    public interface Page { byte[] get() throws IOException; }

    private static final int MAXP = 8;
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final Pattern SAFE_ARR = Pattern.compile("^\\[[0-9eE+.,\\[\\]nul\\- ]*\\]$");

    private final int port;
    private final Page page;
    private ServerSocket ss;
    private volatile boolean running;

    private final Object lock = new Object();
    private final LinkedHashMap<Integer, Client> players = new LinkedHashMap<>();
    private int hostId = -1;
    private String phase = "lobby";
    private int cfgTrack = 0;
    private boolean cfgFill = true;

    public GameServer(int port, Page page) { this.port = port; this.page = page; }

    private static class Client {
        final Socket sock; final OutputStream out; int id; String name = ""; boolean joined;
        Client(Socket s) throws IOException { sock = s; out = s.getOutputStream(); }
        void send(String text) {
            byte[] p = text.getBytes(StandardCharsets.UTF_8);
            try {
                synchronized (out) { writeFrame(out, 0x81, p); }
            } catch (IOException e) { close(); }
        }
        void close() { try { sock.close(); } catch (IOException ignored) { } }
    }

    private static void writeFrame(OutputStream o, int b0, byte[] p) throws IOException {
        int n = p.length;
        if (n < 126) { o.write(b0); o.write(n); }
        else if (n < 65536) { o.write(b0); o.write(126); o.write(n >> 8); o.write(n & 255); }
        else { o.write(b0); o.write(127); o.write(0); o.write(0); o.write(0); o.write(0);
               o.write(n >>> 24); o.write((n >> 16) & 255); o.write((n >> 8) & 255); o.write(n & 255); }
        o.write(p); o.flush();
    }

    public void start() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    final Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    new Thread(() -> handle(s)).start();
                } catch (IOException e) { if (!running) break; }
            }
        }, "kart-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
        List<Client> all;
        synchronized (lock) { all = new ArrayList<>(players.values()); players.clear(); hostId = -1; phase = "lobby"; }
        for (Client c : all) c.close();
    }

    // ---------- connessione ----------
    private void handle(Socket s) {
        Client c = null;
        try {
            InputStream in = new BufferedInputStream(s.getInputStream());
            String head = readHead(in);
            if (head == null) { s.close(); return; }
            String[] lines = head.split("\r\n");
            String[] rl = lines[0].split(" ");
            String path = rl.length > 1 ? rl[1] : "/";
            Map<String, String> h = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':');
                if (k > 0) h.put(lines[i].substring(0, k).trim().toLowerCase(Locale.ROOT), lines[i].substring(k + 1).trim());
            }
            String key = h.get("sec-websocket-key");
            if (key == null) {   // richiesta HTTP normale: servi la pagina
                OutputStream o = s.getOutputStream();
                if (path.equals("/") || path.startsWith("/?") || path.startsWith("/index.html")) {
                    byte[] body = page.get();
                    o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + body.length +
                            "\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    o.write(body);
                } else {
                    o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                }
                o.flush(); s.close(); return;
            }
            String acc = java.util.Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.UTF_8)));
            s.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: " + acc + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            c = new Client(s);
            while (running) {
                int b0 = in.read(), b1 = in.read();
                if (b0 < 0 || b1 < 0) break;
                int op = b0 & 15;
                boolean masked = (b1 & 128) != 0;
                long len = b1 & 127;
                if (len == 126) len = (in.read() << 8) | in.read();
                else if (len == 127) { long v = 0; for (int i = 0; i < 8; i++) v = (v << 8) | in.read(); len = v; }
                if (len > (1 << 20) || len < 0) break;
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask);
                byte[] data = new byte[(int) len];
                readFully(in, data);
                if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                if (op == 8) break;
                if (op == 9) { synchronized (c.out) { writeFrame(c.out, 0x8A, data); } }
                else if (op == 1) onMsg(c, new String(data, StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) drop(c);
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            sb.append((char) c);
            int n = sb.length();
            if (n >= 4 && sb.charAt(n - 1) == '\n' && sb.charAt(n - 2) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 4) == '\r') return sb.toString();
            if (n > 16384) return null;
        }
        return null;
    }
    private static void readFully(InputStream in, byte[] b) throws IOException {
        int o = 0;
        while (o < b.length) { int r = in.read(b, o, b.length - o); if (r < 0) throw new EOFException(); o += r; }
    }

    // ---------- JSON a mano (i messaggi del client hanno forma fissa) ----------
    private static String str(String m, String key) {
        Matcher x = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(m);
        return x.find() ? x.group(1) : null;
    }
    private static String raw(String m, String key) {   // valore array dopo "key":
        int i = m.indexOf("\"" + key + "\":");
        int j = m.lastIndexOf('}');
        if (i < 0 || j < i) return null;
        String v = m.substring(i + key.length() + 3, j).trim();
        return (v.length() < 20000 && SAFE_ARR.matcher(v).matches()) ? v : null;
    }
    private static String clean(String s) {
        s = s.replaceAll("[\\\\\"\\p{Cntrl}<>&]", "").trim();
        if (s.isEmpty()) s = "Pilota";
        return s.length() > 14 ? s.substring(0, 14) : s;
    }

    // ---------- logica stanza ----------
    private String lobbyJson() {
        StringBuilder sb = new StringBuilder("{\"t\":\"lobby\",\"phase\":\"" + phase + "\",\"host\":" + hostId +
                ",\"cfg\":{\"track\":" + cfgTrack + ",\"fill\":" + cfgFill + "},\"players\":[");
        sb.append(playersJson()).append("]}");
        return sb.toString();
    }
    private String playersJson() {
        StringBuilder sb = new StringBuilder(); boolean first = true;
        for (Client q : players.values()) { if (!first) sb.append(','); first = false; sb.append("{\"id\":").append(q.id).append(",\"name\":\"").append(q.name).append("\"}"); }
        return sb.toString();
    }
    private List<Client> snapshot(Client except) {
        List<Client> l = new ArrayList<>();
        synchronized (lock) { for (Client q : players.values()) if (q != except) l.add(q); }
        return l;
    }
    private void bcast(String msg, Client except) { for (Client q : snapshot(except)) q.send(msg); }

    private void onMsg(Client p, String m) {
        String t = str(m, "t");
        if (t == null) return;
        if (t.equals("join")) {
            synchronized (lock) {
                if (p.joined) return;
                if (phase.equals("race")) { p.send("{\"t\":\"busy\"}"); p.close(); return; }
                if (players.size() >= MAXP) { p.send("{\"t\":\"full\"}"); p.close(); return; }
                int id = 1; while (players.containsKey(id)) id++;
                String nm = str(m, "name");
                p.id = id; p.name = clean(nm == null ? "" : nm); p.joined = true;
                players.put(id, p);
                if (hostId < 0) hostId = id;
                p.send("{\"t\":\"welcome\",\"id\":" + id + "}");
                bcast(lobbyJson(), null);
            }
            return;
        }
        if (!p.joined) return;
        if (t.equals("state")) {
            String s = raw(m, "s");
            if (s != null) bcast("{\"t\":\"state\",\"id\":" + p.id + ",\"s\":" + s + "}", p);
            return;
        }
        synchronized (lock) {
            boolean isHost = p.id == hostId;
            if (t.equals("cfg") && isHost && phase.equals("lobby")) {
                Matcher a = Pattern.compile("\"track\"\\s*:\\s*(\\d)").matcher(m);
                cfgTrack = a.find() ? Math.min(3, Integer.parseInt(a.group(1))) : 0;
                cfgFill = m.contains("\"fill\":true");
                bcast(lobbyJson(), null);
            } else if (t.equals("start") && isHost && phase.equals("lobby")) {
                phase = "race";
                int bots = cfgFill ? Math.max(0, MAXP - players.size()) : 0;
                bcast("{\"t\":\"start\",\"track\":" + cfgTrack + ",\"humans\":[" + playersJson() + "],\"bots\":" + bots + ",\"host\":" + hostId + "}", null);
            } else if (t.equals("reset") && isHost) {
                phase = "lobby";
                bcast(lobbyJson(), null);
            } else if (t.equals("bots") && isHost) {
                String b = raw(m, "b");
                if (b != null) bcast("{\"t\":\"bots\",\"b\":" + b + "}", p);
            }
        }
    }

    private void drop(Client p) {
        synchronized (lock) {
            if (!p.joined || players.get(p.id) != p) return;
            players.remove(p.id);
            if (hostId == p.id) hostId = players.isEmpty() ? -1 : Collections.min(players.keySet());
            if (players.isEmpty()) { phase = "lobby"; return; }
            if (phase.equals("race")) bcast("{\"t\":\"left\",\"id\":" + p.id + ",\"host\":" + hostId + "}", null);
            bcast(lobbyJson(), null);
        }
    }
}
