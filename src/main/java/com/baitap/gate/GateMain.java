package com.baitap.gate;

import com.baitap.gate.db.GateDatabase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

// Các thư viện dựng Web Server và gọi HTTP nội tại của Java
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

// Các thư viện tiện ích (Collection, Concurrency)
import java.util.Properties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class GateMain {

    // ==========================================================
    // TÀI NGUYÊN DÙNG CHUNG (P2P STATE)
    // ==========================================================
    
    // 1. Đồng hồ Lamport (Global Clock) - Có khóa bảo vệ đa luồng
    public static int lamportClock = 0;
    public static final Object clockLock = new Object();

    // 2. Cấu trúc dữ liệu của 1 dòng lịch sử
    public static class LogEntry implements Comparable<LogEntry> {
        public int clock;
        public int gateId;
        public String message;

        public LogEntry(int clock, int gateId, String message) {
            this.clock = clock;
            this.gateId = gateId;
            this.message = message;
        }

        // THUẬT TOÁN SẮP XẾP: Ưu tiên Clock lớn nhất (mới nhất) lên đầu. Nếu trùng Clock thì Gate ID lớn hơn lên đầu.
        @Override
        public int compareTo(LogEntry other) {
            if (this.clock != other.clock) {
                return Integer.compare(other.clock, this.clock); 
            }
            return Integer.compare(other.gateId, this.gateId); 
        }
    }

    // 3. Cuốn sổ lưu lịch sử chung (Đã bọc khóa Synchronized an toàn)
    public static final List<LogEntry> lichSuChung = Collections.synchronizedList(new ArrayList<>());


    // ==========================================================
    // HÀM CHẠY CHÍNH (MAIN)
    // ==========================================================
    public static void main(String[] args) throws Exception {
        Properties props = loadProperties();
        
        // 1. LẤY ID CỦA CỔNG
        String gateId = firstNonBlank(System.getenv("GATE_ID"), props.getProperty("gate.id"));
        if (gateId == null || gateId.isBlank()) {
            gateId = "1";
        }
        final String currentGateId = gateId;

        // 2. KẾT NỐI DATABASE AIVEN
        String jdbcUrl = firstNonBlank(System.getenv("DB_URL"), System.getenv("JDBC_URL"), props.getProperty("db.url"));
        String dbUser = firstNonBlank(System.getenv("DB_USER"), props.getProperty("db.user"));
        String dbPassword = firstNonBlank(System.getenv("DB_PASSWORD"), props.getProperty("db.password"));
        
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            System.err.println("Set db.url or DB_URL / JDBC_URL");
            System.exit(1);
        }

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(jdbcUrl.trim());
        if (dbUser != null) hc.setUsername(dbUser);
        if (dbPassword != null) hc.setPassword(dbPassword);
        hc.setMaximumPoolSize(4);
        
        HikariDataSource ds = new HikariDataSource(hc);
        GateDatabase db = new GateDatabase(ds);
        db.runSchema();

        System.out.println("Cổng " + currentGateId + " đang khởi động P2P với thuật toán Lamport...");
        Runtime.getRuntime().addShutdownHook(new Thread(ds::close));

        // 3. KHỞI TẠO WEB SERVER
        int port = parseInt(System.getenv("PORT"), 8080);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        // --- API 1: HIỂN THỊ GIAO DIỆN WEB CHO NGƯỜI DÙNG ---
        server.createContext("/", exchange -> {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                try (InputStream is = GateMain.class.getClassLoader().getResourceAsStream("index.html")) {
                    if (is != null) {
                        byte[] htmlBytes = is.readAllBytes();
                        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
                        exchange.sendResponseHeaders(200, htmlBytes.length);
                        OutputStream os = exchange.getResponseBody();
                        os.write(htmlBytes);
                        os.close();
                    } else {
                        String response = "<h1>Cổng " + currentGateId + " đang chạy P2P</h1><p>Lỗi: Chưa tìm thấy file index.html</p>";
                        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
                        exchange.sendResponseHeaders(200, response.getBytes().length);
                        OutputStream os = exchange.getResponseBody();
                        os.write(response.getBytes());
                        os.close();
                    }
                } catch (Exception e) {
                    System.out.println("Lỗi load giao diện: " + e.getMessage());
                }
            }
        });

        // --- API 2: NHẬN XE TỪ WEB GỬI VÀO ---
        server.createContext("/api/nhan-xe", exchange -> {
            exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String bienSo = "";

                if (query != null && query.contains("bienSo=")) {
                    bienSo = query.split("bienSo=")[1].split("&")[0];
                }

                if (!bienSo.isEmpty()) {
                    String jobId = java.util.UUID.randomUUID().toString();
                    
                    try {
                        // A. Lưu vào Database
                        db.insertProcessed(jobId, bienSo, "Vao bai");
                        System.out.println("[DB] Đã lưu xe " + bienSo + " vào Database của Cổng " + currentGateId);
                        
                        // B. Thuật toán LAMPORT: Tăng đồng hồ khi có sự kiện nội bộ
                        int currentClock;
                        synchronized(clockLock) {
                            lamportClock++;
                            currentClock = lamportClock;
                        }

                        // C. Cập nhật vào sổ chung và Sắp xếp
                        String msg = "Xe " + bienSo + " vừa vào bãi (Xử lý bởi Cổng " + currentGateId + ")";
                        synchronized(lichSuChung) {
                            lichSuChung.add(new LogEntry(currentClock, Integer.parseInt(currentGateId), msg));
                            Collections.sort(lichSuChung);
                            if(lichSuChung.size() > 20) lichSuChung.remove(lichSuChung.size() - 1);
                        }

                        // D. Phát loa cho anh em (Gửi kèm số Đồng hồ)
                        phatLoaChoAnhEm(bienSo, currentGateId, currentClock);

                    } catch (Exception e) {
                        System.out.println("Lỗi xử lý xe: " + e.getMessage());
                    }
                }

                String response = "OK";
                exchange.sendResponseHeaders(200, response.getBytes().length);
                OutputStream os = exchange.getResponseBody();
                os.write(response.getBytes());
                os.close();
            }
        });

        // --- API 3: ĐÔI TAI LẮNG NGHE ANH EM BÁO CÁO (P2P SYNC) ---
        server.createContext("/api/dong-bo", exchange -> {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                InputStream is = exchange.getRequestBody();
                String payload = new String(is.readAllBytes(), StandardCharsets.UTF_8);

                // Dữ liệu nhận được có dạng: "CLOCK|GATE_ID|BIEN_SO"
                String[] parts = payload.split("\\|");
                if(parts.length == 3) {
                    int receivedClock = Integer.parseInt(parts[0]);
                    int receivedGateId = Integer.parseInt(parts[1]);
                    String bienSo = parts[2];

                    // A. Thuật toán LAMPORT: Cập nhật đồng hồ Local
                    synchronized(clockLock) {
                        lamportClock = Math.max(lamportClock, receivedClock) + 1;
                    }

                    // B. Ghi sổ và Sắp xếp lại toàn bộ
                    String msg = "[P2P] Xe " + bienSo + " vừa qua Cổng " + receivedGateId;
                    synchronized(lichSuChung) {
                        lichSuChung.add(new LogEntry(receivedClock, receivedGateId, msg));
                        Collections.sort(lichSuChung);
                        if(lichSuChung.size() > 20) lichSuChung.remove(lichSuChung.size() - 1);
                    }
                    System.out.println(">>> [P2P SYNC] Cập nhật xe " + bienSo + " | Lamport Clock: " + lamportClock);
                }

                exchange.sendResponseHeaders(200, "OK".getBytes().length);
                exchange.getResponseBody().write("OK".getBytes());
                exchange.getResponseBody().close();
            }
        });

        // --- API 4: CHO GIAO DIỆN WEB HỎI THĂM LỊCH SỬ ---
        server.createContext("/api/lich-su", exchange -> {
            exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                
                String data;
                synchronized(lichSuChung) {
                    List<String> stringLogs = new ArrayList<>();
                    for(LogEntry entry : lichSuChung) {
                        // Thêm giao diện T=... siêu ngầu cho màn hình Hacker
                        String formattedMsg = entry.message + " <span style='font-size:11px; opacity:0.5; color:#06b6d4'>(Lamport T=" + entry.clock + ")</span>";
                        stringLogs.add(formattedMsg);
                    }
                    data = String.join(",", stringLogs);
                }

                byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=UTF-8");
                exchange.sendResponseHeaders(200, bytes.length);
                OutputStream os = exchange.getResponseBody();
                os.write(bytes);
                os.close();
            }
        });

        // Chạy Server
        server.start();
        System.out.println("Đã mở các luồng API P2P tại port " + port);
    }

    // ==========================================================
    // CÁI MIỆNG: HÀM GỬI THÔNG BÁO CHO CÁC SERVER KHÁC
    // ==========================================================
    public static void phatLoaChoAnhEm(String bienSoXe, String congHienTai, int currentClock) {
        String peerServers = System.getenv("PEER_SERVERS");
        if (peerServers == null || peerServers.isBlank()) {
            return;
        }

        String[] peers = peerServers.split(",");
        HttpClient client = HttpClient.newHttpClient();
        
        // Đóng gói bưu kiện chuẩn P2P: CLOCK | GATE_ID | BIEN_SO
        String payload = currentClock + "|" + congHienTai + "|" + bienSoXe;

        for (String peerUrl : peers) {
            try {
                String targetUrl = peerUrl.trim() + "/api/dong-bo";
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(targetUrl))
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();

                client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                      .thenAccept(response -> System.out.println("Đã đồng bộ Clock T=" + currentClock + " cho: " + targetUrl));
            } catch (Exception e) {
                System.out.println("Cảnh báo: Cổng " + peerUrl + " đang sập!");
            }
        }
    }

    // ==========================================================
    // CÁC HÀM TIỆN ÍCH
    // ==========================================================
    private static Properties loadProperties() throws IOException {
        Properties props = new Properties();
        try (InputStream in = GateMain.class.getClassLoader().getResourceAsStream("application.properties")) {
            if (in != null) {
                props.load(in);
            }
        }
        return props;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static int parseInt(String s, int defaultValue) {
        if (s == null || s.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}