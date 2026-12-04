import com.b1t.tvcast.core.CastServer;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * Runs the TV's server on the Mac so the web sender can be developed and tested
 * without the TV. Open the printed receiver URL in one browser tab (it plays the
 * role of the TV screen) and the sender URL on a phone or another tab.
 *
 *   ./dev.sh            (compiles and runs this)
 */
public class DevMain {
    public static void main(String[] args) throws Exception {
        File web = new File(args.length > 0 ? args[0] : "web").getCanonicalFile();
        File data = new File(args.length > 1 ? args[1] : "dev/.data").getCanonicalFile();
        int http = args.length > 2 ? Integer.parseInt(args[2]) : 8080;
        int https = args.length > 3 ? Integer.parseInt(args[3]) : 8443;

        CastServer server = new CastServer(path -> {
            File f = new File(web, path).getCanonicalFile();
            if (!f.getPath().startsWith(web.getPath()) || !f.isFile()) return null;
            return new FileInputStream(f);
        }, data, new CastServer.Listener() {
            @Override public void wakeReceiver() { System.out.println("[wake] a sender is waiting for the receiver page"); }
            @Override public void log(String msg) { System.out.println("[tvcast] " + msg); }
        }, http, https);
        server.start();
        System.out.println();
        System.out.println("  Receiver (the 'TV'):  http://localhost:" + http + "/receiver#k=" + server.receiverKey());
        System.out.println("  Sender:               " + server.senderUrl() + "?pin=" + server.pin());
        System.out.println("  PIN:                  " + server.pin());
        System.out.println();
        Thread.currentThread().join();
    }
}
