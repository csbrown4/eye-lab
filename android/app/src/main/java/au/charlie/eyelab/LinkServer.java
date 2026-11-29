package au.charlie.eyelab;

import android.content.Context;
import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The link to a computer, inside the app: a tiny web server on port 8765. Any computer that can reach the tablet
 *  (USB tethering, the same Wi-Fi, or the tablet's hotspot) opens http://<tablet>:8765/ in a plain browser and gets
 *  the instructor console; console and tests talk over a WebSocket, guarded by a 4-digit code shown on the tablet.
 *  Nothing has to be installed on the computer. */
public class LinkServer {
  public interface Listener { void onMessage(String text); void onClients(int n); }
  public static final int PORT = 8765;
  private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
  private final Context ctx;
  private final Listener ls;
  private final String pin;
  private ServerSocket ss;
  private volatile boolean running;
  private final Set<Client> clients = Collections.synchronizedSet(new HashSet<Client>());
  private final ExecutorService sendExec = Executors.newSingleThreadExecutor();

  public LinkServer(Context c, String pin, Listener l) { this.ctx = c; this.pin = pin; this.ls = l; }

  public synchronized void start() throws IOException {
    if (running) return;
    ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(PORT));
    running = true;
    Thread t = new Thread(this::acceptLoop, "eyelab-link");
    t.setDaemon(true);
    t.start();
  }

  public synchronized void stop() {
    running = false;
    try { if (ss != null) ss.close(); } catch (Exception ignored) { }
    for (Client c : snapshot()) c.close();
    clients.clear();
  }

  public boolean isRunning() { return running; }
  public int clientCount() { return clients.size(); }

  /** to every console */
  public void broadcast(String text) {
    final byte[] fr = frame(text);
    sendExec.execute(() -> { for (Client c : snapshot()) c.write(fr); });
  }

  private List<Client> snapshot() { synchronized (clients) { return new ArrayList<>(clients); } }

  private void acceptLoop() {
    while (running) {
      try {
        final Socket s = ss.accept();
        Thread t = new Thread(() -> handle(s), "eyelab-conn");
        t.setDaemon(true);
        t.start();
      } catch (IOException e) { if (!running) return; }
    }
  }

  private void handle(Socket s) {
    try {
      s.setTcpNoDelay(true);
      InputStream in = new BufferedInputStream(s.getInputStream());
      OutputStream out = s.getOutputStream();
      String head = readHead(in);
      if (head == null) { s.close(); return; }
      String[] lines = head.split("\r\n");
      String[] rl = lines[0].split(" ");
      if (rl.length < 2 || !"GET".equals(rl[0])) { respond(out, 405, "text/plain", bytes("GET only")); s.close(); return; }
      Map<String, String> h = new HashMap<>();
      for (int i = 1; i < lines.length; i++) {
        int c = lines[i].indexOf(':');
        if (c > 0) h.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
      }
      String path = rl[1], query = "";
      int q = path.indexOf('?');
      if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
      String up = h.get("upgrade");
      if ("/ws".equals(path) && up != null && up.equalsIgnoreCase("websocket")) { websocket(s, in, out, h, query); return; }
      if ("/".equals(path) || "/control".equals(path) || "/control.html".equals(path)) respond(out, 200, "text/html; charset=utf-8", readAsset("control.html"));
      else if ("/favicon.ico".equals(path)) respond(out, 204, "text/plain", new byte[0]);
      else respond(out, 404, "text/plain", bytes("not found"));
      s.close();
    } catch (Exception e) { try { s.close(); } catch (Exception ignored) { } }
  }

  private void websocket(Socket s, InputStream in, OutputStream out, Map<String, String> h, String query) throws Exception {
    String key = h.get("sec-websocket-key");
    if (key == null) { respond(out, 400, "text/plain", bytes("no key")); s.close(); return; }
    String accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest(bytes(key + GUID)), Base64.NO_WRAP);
    out.write(bytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n"));
    out.flush();
    Client c = new Client(s, out);
    String given = "";
    for (String kv : query.split("&")) if (kv.startsWith("pin=")) given = kv.substring(4);
    if (!pin.equals(given)) {   // wrong or missing code: close with 4001 so the console asks for it
      c.write(new byte[]{(byte) 0x88, 6, 0x0F, (byte) 0xA1, 'c', 'o', 'd', 'e'});
      c.close();
      return;
    }
    clients.add(c);
    c.write(frame("{\"t\":\"link\",\"tablet\":true,\"app\":true}"));
    ls.onClients(clients.size());
    ls.onMessage("{\"t\":\"hello\"}");          // the tests send their full state to the new console
    try {
      while (running) {
        String m = readMessage(in, c);
        if (m == null) break;
        ls.onMessage(m);
      }
    } catch (Exception ignored) {
    } finally {
      c.close();
      ls.onClients(clients.size());
    }
  }

  private String readMessage(InputStream in, Client c) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    while (true) {
      int b0 = in.read(), b1 = in.read();
      if (b0 < 0 || b1 < 0) return null;
      boolean fin = (b0 & 0x80) != 0;
      int op = b0 & 0x0F;
      boolean masked = (b1 & 0x80) != 0;
      long len = b1 & 0x7F;
      if (len == 126) { byte[] l2 = readFully(in, 2); len = ((l2[0] & 0xFF) << 8) | (l2[1] & 0xFF); }
      else if (len == 127) { byte[] l8 = readFully(in, 8); len = 0; for (byte x : l8) len = (len << 8) | (x & 0xFF); }
      if (len > 16_000_000) return null;
      byte[] mask = masked ? readFully(in, 4) : null;
      byte[] data = readFully(in, (int) len);
      if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
      if (op == 8) return null;                                     // close
      if (op == 9) { byte[] p = new byte[2 + Math.min(125, data.length)]; p[0] = (byte) 0x8A; p[1] = (byte) (p.length - 2); System.arraycopy(data, 0, p, 2, p.length - 2); c.write(p); continue; }
      if (op == 10) continue;
      buf.write(data);
      if (fin) return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  private static byte[] readFully(InputStream in, int n) throws IOException {
    byte[] b = new byte[n];
    int o = 0;
    while (o < n) { int r = in.read(b, o, n - o); if (r < 0) throw new IOException("closed"); o += r; }
    return b;
  }

  static byte[] frame(String text) {
    byte[] p = bytes(text);
    int n = p.length, hl = n < 126 ? 2 : n < 65536 ? 4 : 10;
    byte[] f = new byte[hl + n];
    f[0] = (byte) 0x81;
    if (n < 126) f[1] = (byte) n;
    else if (n < 65536) { f[1] = 126; f[2] = (byte) (n >> 8); f[3] = (byte) n; }
    else { f[1] = 127; for (int i = 0; i < 8; i++) f[2 + i] = (byte) ((long) n >> (56 - 8 * i)); }
    System.arraycopy(p, 0, f, hl, n);
    return f;
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int state = 0;
    while (b.size() < 16384) {
      int c = in.read();
      if (c < 0) return null;
      b.write(c);
      state = (c == '\r' && (state == 0 || state == 2)) ? state + 1 : (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
      if (state == 4) return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }
    return null;
  }

  private static void respond(OutputStream out, int code, String type, byte[] body) throws IOException {
    String st = code == 200 ? "OK" : code == 204 ? "No Content" : code == 400 ? "Bad Request" : code == 405 ? "Method Not Allowed" : "Not Found";
    out.write(bytes("HTTP/1.1 " + code + " " + st + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"));
    out.write(body);
    out.flush();
  }

  private byte[] readAsset(String name) throws IOException {
    try (InputStream a = ctx.getAssets().open(name)) {
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      byte[] buf = new byte[16384];
      int r;
      while ((r = a.read(buf)) > 0) b.write(buf, 0, r);
      return b.toByteArray();
    }
  }

  private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

  private class Client {
    final Socket s; final OutputStream out;
    Client(Socket s, OutputStream out) { this.s = s; this.out = out; }
    synchronized void write(byte[] b) { try { out.write(b); out.flush(); } catch (IOException e) { close(); } }
    void close() { clients.remove(this); try { s.close(); } catch (Exception ignored) { } }
  }
}
