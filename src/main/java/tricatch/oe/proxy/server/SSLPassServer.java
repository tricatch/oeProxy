package tricatch.oe.proxy.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.cfg.Config;
import tricatch.oe.proxy.cfg.attr.Https;
import tricatch.oe.proxy.pass.PassRequestExecutor;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;

public class SSLPassServer implements Runnable {

    private static final Logger logger = LoggerFactory.getLogger(SSLPassServer.class);

    private static final long ACCEPT_RETRY_MS = 100;

    private volatile RunState runState = RunState.INIT;
    private volatile boolean running = true;
    private volatile ServerSocket svrSocket = null;
    private volatile SSLSocketFactory sslSocketFactory = null;
    /** The local address to listen on; null means every interface. */
    private final java.net.InetAddress bindAddress;

    /** A listener on every interface. */
    public SSLPassServer() {
        this(null);
    }

    /** A listener on {@code bindAddress}, or on every interface when it is null. */
    public SSLPassServer(java.net.InetAddress bindAddress) {
        this.bindAddress = bindAddress;
    }

    public void stop(){
        this.running = false;
        if( this.svrSocket!=null ) try{ this.svrSocket.close(); }catch (Exception e){}
    }

    public RunState getRunState(){

        return this.runState;
    }

    /** Opens the port, on the caller's thread so that a failure reaches it; {@link #run} then accepts. */
    public void open() throws IOException {
        sslSocketFactory = ReverseProxyServer.getSslContext().getSocketFactory();
        // Backlog 0 keeps the platform default; a null bind address means every interface.
        svrSocket = new ServerSocket(ReverseProxyServer.getConfig().getHttps().getPort(), 0, bindAddress);
        this.runState = RunState.RUNNING;
    }

    public void run() {

        Config config = ReverseProxyServer.getConfig();
        String clazzName = this.getClass().getSimpleName();

        try {

            Thread.currentThread().setName(bindAddress == null ? "pt-https-pass" : "pt-https-pass-" + bindAddress.getHostAddress());

            Https https = config.getHttps();

            logger.info("{} running...", clazzName);
            logger.info("{} port: {}", clazzName, svrSocket.getLocalPort());
            logger.info("{} bind: {}", clazzName, bindAddress == null ? "*" : bindAddress.getHostAddress());
            logger.info("{} client.connect.timeout: {}", clazzName, https.getConnectTimeout() );
            logger.info("{} client.read.timeout: {}", clazzName, https.getReadTimeout() );

            while (running) {

                // A transient accept() failure (e.g. a momentary "too many open files") must not
                // take down the whole listener — only stop() (which closes svrSocket, turning
                // the next accept() into a expected "Socket closed") should end this loop.
                Socket socket;
                try {
                    socket = svrSocket.accept();
                } catch (Exception | Error e) {
                    if (!running || svrSocket.isClosed()) break;
                    logger.error("errorSslPassServerAccept - " + e.getMessage(), e);
                    Thread.sleep(ACCEPT_RETRY_MS); // it may last, and accept() fails at once then
                    continue;
                }

                if (socket == null) continue;

                if (logger.isDebugEnabled()){
                    logger.debug("New client - h{}", socket.hashCode());
                }

                try {
                    socket.setSoTimeout(https.getReadTimeout());
                    // Headers and body are flushed apart: the body would wait for the other side's delayed ACK.
                    socket.setTcpNoDelay(true);
                    // Layered, so that the connection below stays at hand: closing it alone is how a
                    // response that broke off is told from one that ended (see abortClient).
                    SSLSocket sslSocket = (SSLSocket) sslSocketFactory.createSocket(socket, null, true); // server side
                    sslSocket.setEnabledProtocols(new String[] { "TLSv1.2", "TLSv1.3" });
                    VThreadExecutor.run(new PassRequestExecutor(sslSocket, socket, https.getConnectTimeout(), https.getReadTimeout()));
                } catch (Exception | Error e) {
                    // An Error too (no memory left, say): it is this connection's, not the listener's.
                    logger.error("errorSslPassServerDispatch - " + e.getMessage(), e);
                    try { socket.close(); } catch (Exception ce) {}
                }
            }

        } catch (Exception | Error e) {
            if( "Socket closed".equals(e.getMessage()) ) logger.error( "sslPassServer socket closed");
            else logger.error("errorSslPassServer - " + e.getMessage(), e);
        } finally {
            this.runState = RunState.STOPPED;
            if( svrSocket!=null ) try{ svrSocket.close(); } catch (Exception e){}
        }

        logger.info("{} stopped...", clazzName);
    }
}
