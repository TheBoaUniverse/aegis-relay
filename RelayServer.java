import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Aegis online relay. A host opens a WebSocket to /host and gets a 6-letter code.
 * Players open /join?code=XXXXXX. The relay passes game packets between them; the world runs on the host.
 *
 * Host <-> relay binary frames: [op][int id][payload]
 *   relay -> host: 1 = player joined, 2 = data from player, 3 = player left
 *   host -> relay: 2 = data for player, 3 = kick player
 * Player <-> relay: binary frames are raw game packets. Text "OK" = joined, "ERR ..." = refused.
 *
 * No dependencies: plain Java 21. Render gives the port in $PORT and handles HTTPS in front.
 */
public class RelayServer{
    static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    static final int MAX_ROOMS = 60, MAX_PLAYERS = 10, MAX_FRAME = 2 * 1024 * 1024;
    static final Map<String, Room> rooms = new ConcurrentHashMap<>();
    static final SecureRandom random = new SecureRandom();
    static final AtomicLong bytes = new AtomicLong();
    static final long started = System.currentTimeMillis();

    public static void main(String[] args) throws Exception{
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", args.length > 0 ? args[0] : "10000"));
        ServerSocket server = new ServerSocket(port);
        log("Aegis relay listening on " + port);
        //keep sockets alive through proxies
        Thread.ofPlatform().daemon().start(() -> {
            while(true){
                try{ Thread.sleep(20000); }catch(InterruptedException e){ return; }
                for(Room r : rooms.values()){
                    r.host.ping();
                    r.players.values().forEach(Peer::ping);
                }
            }
        });
        while(true){
            Socket s = server.accept();
            Thread.ofVirtual().start(() -> handle(s));
        }
    }

    static void log(String s){
        System.out.println(new Date() + "  " + s);
    }

    static void handle(Socket s){
        try{
            s.setTcpNoDelay(true);
            s.setSoTimeout(0);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String requestLine = readLine(in);
            if(requestLine == null) { s.close(); return; }
            Map<String, String> headers = new HashMap<>();
            String line;
            while((line = readLine(in)) != null && !line.isEmpty()){
                int i = line.indexOf(':');
                if(i > 0) headers.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
            }
            String[] parts = requestLine.split(" ");
            String target = parts.length > 1 ? parts[1] : "/";
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            Map<String, String> query = query(target);

            String key = headers.get("sec-websocket-key");
            if(key == null || !"websocket".equalsIgnoreCase(headers.getOrDefault("upgrade", ""))){
                String body = path.equals("/health") || path.equals("/")
                    ? "Aegis relay OK. Rooms: " + rooms.size() + ", players: " + rooms.values().stream().mapToInt(r -> r.players.size()).sum() + "\n"
                    : "Not found\n";
                int code = body.startsWith("Not") ? 404 : 200;
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 " + code + " OK\r\nContent-Type: text/plain\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(b);
                out.flush();
                s.close();
                return;
            }

            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            Peer peer = new Peer(s, in, out);

            if(path.equals("/host")) host(peer, query);
            else if(path.equals("/join")) join(peer, query);
            else{ peer.sendText("ERR Unknown address"); peer.close(); }
        }catch(Exception e){
            try{ s.close(); }catch(IOException ignored){}
        }
    }

    static void host(Peer peer, Map<String, String> q) throws IOException{
        if(rooms.size() >= MAX_ROOMS){ peer.sendText("ERR The online server is full right now. Try again later."); peer.close(); return; }
        String code;
        do{
            StringBuilder b = new StringBuilder();
            for(int i = 0; i < 6; i++) b.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
            code = b.toString();
        }while(rooms.containsKey(code));
        Room room = new Room(code, peer, q.getOrDefault("game", "game"));
        rooms.put(code, room);
        log("Room " + code + " opened (" + room.game + "), rooms: " + rooms.size());
        peer.sendText("CODE " + code);
        try{
            while(true){
                Frame f = peer.read();
                if(f == null) break;
                if(f.op != 2 || f.data.length < 5) continue;
                int op = f.data[0];
                int id = ((f.data[1] & 0xff) << 24) | ((f.data[2] & 0xff) << 16) | ((f.data[3] & 0xff) << 8) | (f.data[4] & 0xff);
                Peer p = room.players.get(id);
                if(p == null) continue;
                if(op == 2){
                    p.sendBinary(f.data, 5, f.data.length - 5);
                }else if(op == 3){
                    room.players.remove(id);
                    p.close();
                }
            }
        }finally{
            rooms.remove(code);
            for(Peer p : room.players.values()){ p.sendText("ERR The host left the game."); p.close(); }
            peer.close();
            log("Room " + code + " closed, rooms: " + rooms.size());
        }
    }

    static void join(Peer peer, Map<String, String> q) throws IOException{
        String code = q.getOrDefault("code", "").trim().toUpperCase(Locale.ROOT);
        Room room = rooms.get(code);
        if(room == null){ peer.sendText("ERR No game with code " + code + ". Check the code with the host."); peer.close(); return; }
        if(room.players.size() >= MAX_PLAYERS){ peer.sendText("ERR That game is full."); peer.close(); return; }
        int id = room.nextId.incrementAndGet();
        room.players.put(id, peer);
        room.host.sendBinary(header(1, id), 0, 5);
        peer.sendText("OK");
        try{
            while(true){
                Frame f = peer.read();
                if(f == null) break;
                if(f.op != 2) continue;
                byte[] msg = new byte[5 + f.data.length];
                System.arraycopy(header(2, id), 0, msg, 0, 5);
                System.arraycopy(f.data, 0, msg, 5, f.data.length);
                room.host.sendBinary(msg, 0, msg.length);
            }
        }finally{
            if(room.players.remove(id) != null) room.host.sendBinary(header(3, id), 0, 5);
            peer.close();
        }
    }

    static byte[] header(int op, int id){
        return new byte[]{(byte)op, (byte)(id >>> 24), (byte)(id >>> 16), (byte)(id >>> 8), (byte)id};
    }

    static Map<String, String> query(String target){
        Map<String, String> map = new HashMap<>();
        int i = target.indexOf('?');
        if(i < 0) return map;
        for(String kv : target.substring(i + 1).split("&")){
            int e = kv.indexOf('=');
            if(e > 0) map.put(URLDecoder.decode(kv.substring(0, e), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(e + 1), StandardCharsets.UTF_8));
        }
        return map;
    }

    static String readLine(InputStream in) throws IOException{
        StringBuilder b = new StringBuilder();
        int c;
        while((c = in.read()) != -1){
            if(c == '\n') return b.toString().replace("\r", "");
            b.append((char)c);
            if(b.length() > 8192) return null;
        }
        return b.length() == 0 ? null : b.toString();
    }

    static class Room{
        final String code, game;
        final Peer host;
        final Map<Integer, Peer> players = new ConcurrentHashMap<>();
        final AtomicInteger nextId = new AtomicInteger();
        Room(String code, Peer host, String game){ this.code = code; this.host = host; this.game = game; }
    }

    record Frame(int op, byte[] data){}

    static class Peer{
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        volatile boolean closed;

        Peer(Socket socket, InputStream in, OutputStream out){
            this.socket = socket; this.in = in; this.out = new BufferedOutputStream(out, 65536);
        }

        /** Reads one complete message (joins fragments, answers pings). Null when the connection ends. */
        Frame read() throws IOException{
            ByteArrayOutputStream message = null;
            int messageOp = 0;
            while(true){
                int b0 = in.read(), b1 = in.read();
                if(b0 < 0 || b1 < 0) return null;
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                long len = b1 & 0x7f;
                if(len == 126) len = ((long)readByte() << 8) | readByte();
                else if(len == 127){ len = 0; for(int i = 0; i < 8; i++) len = (len << 8) | readByte(); }
                if(len > MAX_FRAME) return null;
                byte[] mask = null;
                if((b1 & 0x80) != 0){ mask = new byte[4]; readFully(mask); }
                byte[] data = new byte[(int)len];
                readFully(data);
                if(mask != null) for(int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                bytes.addAndGet(len);

                if(op == 8) return null; //close
                if(op == 9){ send(10, data, 0, data.length); continue; } //ping -> pong
                if(op == 10) continue; //pong
                if(op == 0){ //continuation
                    if(message == null) return null;
                    message.write(data);
                    if(message.size() > MAX_FRAME) return null;
                    if(fin) return new Frame(messageOp, message.toByteArray());
                    continue;
                }
                if(fin) return new Frame(op, data);
                message = new ByteArrayOutputStream();
                message.write(data);
                messageOp = op;
            }
        }

        int readByte() throws IOException{
            int b = in.read();
            if(b < 0) throw new EOFException();
            return b;
        }

        void readFully(byte[] b) throws IOException{
            int off = 0;
            while(off < b.length){
                int n = in.read(b, off, b.length - off);
                if(n < 0) throw new EOFException();
                off += n;
            }
        }

        void sendText(String text){
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            send(1, b, 0, b.length);
        }

        void sendBinary(byte[] b, int off, int len){
            send(2, b, off, len);
        }

        void ping(){
            send(9, new byte[0], 0, 0);
        }

        synchronized void send(int op, byte[] b, int off, int len){
            if(closed) return;
            try{
                out.write(0x80 | op);
                if(len < 126) out.write(len);
                else if(len < 65536){ out.write(126); out.write(len >>> 8); out.write(len); }
                else{ out.write(127); for(int i = 7; i >= 0; i--) out.write((int)(((long)len) >>> (8 * i))); }
                out.write(b, off, len);
                out.flush();
                bytes.addAndGet(len);
            }catch(IOException e){
                close();
            }
        }

        void close(){
            if(closed) return;
            synchronized(this){
                try{ out.write(0x88); out.write(0); out.flush(); }catch(IOException ignored){}
                closed = true;
            }
            try{ socket.close(); }catch(IOException ignored){}
        }
    }
}
