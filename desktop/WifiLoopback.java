// Run from test_wifi_link.py against the actual Kotlin TLS implementation.
import com.skycatslab.angelika.WifiTls;
import javax.net.ssl.*;
import java.net.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;

class WifiLoopback {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        char[] testPassword = "loopback".toCharArray();
        KeyStore store = KeyStore.getInstance(dir.resolve("mock.p12").toFile(), testPassword);
        byte[] pin = Files.readAllBytes(dir.resolve("client.der"));
        var protocol = WifiTls.INSTANCE;
        var ctx = protocol.context(store, pin, testPassword);
        try (var server = ctx.getServerSocketFactory().createServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(15000);
            System.out.println(server.getLocalPort());
            for (int i = 0; i < 3; i++) {
                try (var peer = (SSLSocket) server.accept()) {
                    var input = protocol.authenticate(peer, pin, 0x4c414431);
                    if (i != 2) throw new AssertionError("Unexpected client accepted");
                    var output = peer.getOutputStream();
                    output.write(1);
                    protocol.receive(input, output, () -> true);
                } catch (IOException expected) {
                    if (i == 2 && !(expected instanceof EOFException)) throw expected;
                }
            }
        }
    }
}
