package cl.transbank.util;

import static cl.transbank.util.HttpUtil.RequestMethod.DELETE;
import static cl.transbank.util.HttpUtil.RequestMethod.GET;
import static cl.transbank.util.HttpUtil.RequestMethod.POST;
import static cl.transbank.util.HttpUtil.RequestMethod.PUT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

import cl.transbank.common.ApiConstants;
import cl.transbank.common.IntegrationApiKeys;
import cl.transbank.common.IntegrationCommerceCodes;
import cl.transbank.common.IntegrationType;
import cl.transbank.util.HttpUtil.RequestMethod;
import cl.transbank.webpay.common.WebpayOptions;
import cl.transbank.webpay.exception.TransbankHttpApiException;
import cl.transbank.webpay.exception.WebpayException;
import cl.transbank.webpay.webpayplus.WebpayPlus;
import com.google.gson.JsonSyntaxException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.NoRouteToHostException;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.model.HttpResponse;

class HttpUtilImplTest {

  static final String USER_AGENT = "Java/" + System.getProperty("java.version");
  static final String OK_HEAD = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n";

  private static ClientAndServer mockServer;
  private final HttpUtilImpl http = HttpUtilImpl.getInstance();

  @BeforeAll
  static void startMockServer() {
    mockServer = ClientAndServer.startClientAndServer();
  }

  @AfterAll
  static void stopMockServer() {
    mockServer.stop();
  }

  @AfterEach
  void restoreDefaults() {
    mockServer.reset();
    http.setConnectTimeout(ApiConstants.REQUEST_TIMEOUT);
    http.setReadTimeout(ApiConstants.REQUEST_TIMEOUT);
    Thread.interrupted();
  }

  @Test
  void getSendsNullQueryAndDefaultHeadersWithoutBody() throws Exception {
    String request = capture(GET, "null", Map.of("Tbk-Api-Key-Id", "597012345678"));

    assertTrue(request.startsWith("GET /path?null HTTP/1.1\r\n"), request);
    assertEquals(List.of("597012345678"), header(request, "Tbk-Api-Key-Id"));
    assertEquals(List.of("*/*"), header(request, "Accept"));
    assertEquals(List.of(USER_AGENT), header(request, "User-Agent"));
    assertEquals(List.of("h2c"), header(request, "Upgrade"));
    assertEquals(1, header(request, "Host").size());
    assertEquals(List.of(), header(request, "Content-Type"));
    assertEquals(List.of(), header(request, "Content-Length"));
  }

  @Test
  void sendingMethodsSendUtf8BodyAndDefaultHeaders() throws Exception {
    String query = "{\"tbk_user\":\"ñandú\"}";
    for (RequestMethod method : List.of(POST, PUT, DELETE)) {
      String request = capture(method, query, Map.of("Tbk-Api-Key-Id", "597012345678"));

      assertTrue(request.startsWith(method + " /path HTTP/1.1\r\n"), request);
      assertTrue(request.endsWith("\r\n\r\n" + query), request);
      assertEquals(List.of(String.valueOf(query.getBytes(UTF_8).length)), header(request, "Content-Length"));
      assertEquals(List.of("UTF-8"), header(request, "Accept-Charset"));
      assertEquals(List.of("application/json"), header(request, "Accept"));
      assertEquals(List.of("application/json;charset=utf-8"), header(request, "Content-Type"));
      assertEquals(List.of("no-cache"), header(request, "Cache-Control"));
      assertEquals(List.of("no-cache"), header(request, "Pragma"));
      assertEquals(List.of(USER_AGENT), header(request, "User-Agent"));
      assertEquals(List.of("597012345678"), header(request, "Tbk-Api-Key-Id"));
      assertEquals(List.of("h2c"), header(request, "Upgrade"));
    }
  }

  @Test
  void clientsBeyondTheCapAreShutDown() throws Exception {
    mockServer.when(request()).respond(response().withStatusCode(200).withBody("{}"));
    http.setConnectTimeout(1001);
    http.request(mockUrl("/cap"), POST, "{}");
    HttpClient first = http.clients.get(1001);

    for (int timeout = 1002; timeout <= 1001 + HttpUtilImpl.MAX_CLIENTS; timeout++) {
      http.setConnectTimeout(timeout);
      assertEquals("{}", http.request(mockUrl("/cap"), POST, "{}"));
    }

    assertEquals(HttpUtilImpl.MAX_CLIENTS, http.clients.size());
    assertFalse(http.clients.containsKey(1001));
    assertTrue(first.awaitTermination(Duration.ofSeconds(5)));
  }

  @Test
  void customHeadersReplaceDefaults() throws Exception {
    String post = capture(POST, "{}", Map.of("accept", "text/plain", "User-Agent", "Merchant/1.0"));
    assertEquals(List.of("text/plain"), header(post, "Accept"));
    assertEquals(List.of("Merchant/1.0"), header(post, "User-Agent"));

    String get = capture(GET, "null", Map.of("Accept", "application/json"));
    assertEquals(List.of("application/json"), header(get, "Accept"));
  }

  @Test
  void nullHeaderValueIsSentEmpty() throws Exception {
    String request = capture(POST, "{}", Collections.singletonMap("Tbk-Api-Key-Secret", null));
    assertEquals(List.of(""), header(request, "Tbk-Api-Key-Secret"));
  }

  @Test
  void emptyBodyIsReturnedAsNull() throws Exception {
    mockServer.when(request()).respond(response().withStatusCode(204));
    assertNull(http.request(mockUrl("/delete"), DELETE, "{\"tbk_user\":\"u\"}"));
  }

  @Test
  void httpErrorsKeepTheirCodeAndMessage() throws Exception {
    assertHttpError(422, "{\"error_message\":\"buy_order is required!\"}", "buy_order is required!");
    assertHttpError(404, null, "Could not obtain a response message from Webpay API");
    assertHttpError(500, "{\"other\":1}", "Unspecified message by Webpay API");
  }

  @Test
  void successfulResponseWithErrorMessageThrowsButArrayDoesNot() throws Exception {
    mockServer.when(request("/object")).respond(response().withStatusCode(200).withBody("{\"error_message\":\"bad\"}"));
    mockServer.when(request("/array")).respond(response().withStatusCode(200).withBody("[{\"error_message\":\"x\"}]"));

    WebpayException e = assertThrowsExactly(WebpayException.class, () -> http.request(mockUrl("/object"), GET, "null"));
    assertEquals("bad", e.getMessage());
    assertEquals("[{\"error_message\":\"x\"}]", http.request(mockUrl("/array"), GET, "null"));
  }

  @Test
  void readTimeoutThrowsSocketTimeoutException() throws Exception {
    mockServer.when(request()).respond(response().withStatusCode(200).withBody("{}").withDelay(TimeUnit.SECONDS, 2));
    http.setReadTimeout(300);

    SocketTimeoutException e = assertThrows(SocketTimeoutException.class,
        () -> http.request(mockUrl("/slow"), POST, "{}"));
    assertEquals("Read timed out", e.getMessage());
  }

  @Test
  void zeroTimeoutsMeanNoLimit() throws Exception {
    mockServer.when(request()).respond(response().withStatusCode(200).withBody("{}"));
    http.setConnectTimeout(0);
    http.setReadTimeout(0);
    assertEquals("{}", http.request(mockUrl("/zero"), POST, "{}"));
  }

  @Test
  void negativeTimeoutsAreRejectedAfterLoggingTheRequest() throws Throwable {
    for (boolean connect : new boolean[] {true, false}) {
      http.setConnectTimeout(connect ? -1 : 1000);
      http.setReadTimeout(connect ? 1000 : -1);
      List<String> logs = captureLogs(() -> {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> http.request(mockUrl("/negative"), POST, "{}"));
        assertEquals("timeouts can't be negative", e.getMessage());
      });
      assertTrue(logs.contains("HTTP Request Query : {}"), logs.toString());
    }
  }

  @Test
  void urlThatIsNotAValidUriFailsWithIOException() throws Exception {
    URL withSpace = new URL("http://localhost:" + mockServer.getPort() + "/a b");
    URL ftp = new URL("ftp://localhost/file");
    for (RequestMethod method : new RequestMethod[] {GET, POST}) {
      for (URL url : new URL[] {withSpace, ftp}) {
        IOException e = assertThrowsExactly(IOException.class, () -> http.request(url, method, "{}"));
        assertEquals("Invalid request URL: " + url, e.getMessage());
      }
    }
  }

  @Test
  void interruptedThreadFailsFastAndKeepsTheFlag() {
    mockServer.when(request()).respond(response().withStatusCode(200).withBody("{}").withDelay(TimeUnit.SECONDS, 5));
    Thread.currentThread().interrupt();

    assertThrowsExactly(InterruptedIOException.class, () -> http.request(mockUrl("/interrupted"), POST, "{}"));
    assertTrue(Thread.interrupted());
  }

  @Test
  void apiKeySecretIsMaskedInLogs() throws Throwable {
    mockServer.when(request()).respond(response().withStatusCode(200).withBody("{}"));
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Tbk-Api-Key-Id", "597012345678");
    headers.put("Tbk-Api-Key-Secret", "super-secret");

    List<String> logs = captureLogs(() -> http.request(mockUrl("/log"), POST, "{}", headers));

    assertEquals(List.of(
        "HTTP URL : " + mockUrl("/log"),
        "HTTP Method : POST",
        "HTTP Header [Tbk-Api-Key-Id] : 597012345678",
        "HTTP Header [Tbk-Api-Key-Secret] : NOT DISPLAYED BY SECURITY REASON",
        "HTTP Request Query : {}",
        "HTTP Response Code : 200"), logs);
  }

  @Test
  void optionsTimeoutReachesTheHttpClient() {
    ClientAndServer server = ClientAndServer.startClientAndServer(8888);
    try {
      server.when(request()).respond(response().withStatusCode(200).withBody("{}").withDelay(TimeUnit.SECONDS, 1));
      WebpayOptions options = new WebpayOptions(
          IntegrationCommerceCodes.WEBPAY_PLUS, IntegrationApiKeys.WEBPAY, IntegrationType.SERVER_MOCK);
      options.setTimeout(300);

      assertThrows(SocketTimeoutException.class, () -> new WebpayPlus.Transaction(options).status("token"));
    } finally {
      server.stop();
    }
  }

  @Test
  void serverStallingMidBodyHitsTheReadTimeout() throws Exception {
    try (RawServer server = new RawServer((socket, n) -> {
      write(socket, "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{\"status\":");
      sleep(10_000);
      return false;
    })) {
      http.setReadTimeout(500);
      SocketTimeoutException e = assertTimeoutPreemptively(Duration.ofSeconds(5),
          () -> assertThrows(SocketTimeoutException.class, () -> http.request(server.url("/stall"), GET, "null")));
      assertEquals("Read timed out", e.getMessage());
    }
  }

  @Test
  void timeoutChangedAfterValidationIsNotUsed() throws Exception {
    try (RawServer server = new RawServer((socket, n) -> {
      sleep(10_000);
      return false;
    })) {
      http.setReadTimeout(300);
      Map<String, String> headers = new HashMap<>(Map.of("X-Probe", "1")) {
        @Override
        public void forEach(BiConsumer<? super String, ? super String> action) {
          http.setReadTimeout(-1);
          super.forEach(action);
        }
      };
      SocketTimeoutException e = assertTimeoutPreemptively(Duration.ofSeconds(5),
          () -> assertThrows(SocketTimeoutException.class, () -> http.request(server.url("/race"), POST, "{}", headers)));
      assertEquals("Read timed out", e.getMessage());
    }
  }

  @Test
  void runtimeExceptionOnAnHttpClientThreadIsAnIOExceptionWithTheCallerStack() throws Exception {
    IllegalStateException broken = new IllegalStateException("broken authenticator");
    Authenticator.setDefault(new Authenticator() {
      @Override
      protected PasswordAuthentication getPasswordAuthentication() {
        throw broken;
      }
    });
    int connectTimeout = 1999;
    try (RawServer server = new RawServer((socket, n) -> {
      write(socket, "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n");
      return true;
    })) {
      http.setConnectTimeout(connectTimeout);
      IOException e = assertThrowsExactly(IOException.class,
          () -> http.request(server.url("/auth"), POST, "{}"));
      assertSame(broken, rootCause(e));
      assertCallerStack(e);
    } finally {
      Authenticator.setDefault(null);
      synchronized (http.clients) {
        HttpClient client = http.clients.remove(connectTimeout);
        if (client != null) client.shutdown();
      }
    }
  }

  @Test
  void redirectWithoutLocationIsAnIOException() throws Exception {
    try (RawServer server = new RawServer((socket, n) -> {
      write(socket, "HTTP/1.1 302 Found\r\nContent-Length: 0\r\n\r\n");
      return true;
    })) {
      IOException e = assertThrowsExactly(IOException.class,
          () -> http.request(server.url("/redirect"), POST, "{}"));
      assertCallerStack(e);
    }
  }

  @Test
  void proxyRefusingTheTunnelIsA407As621() throws Exception {
    ProxySelector original = ProxySelector.getDefault();
    int connectTimeout = 1998;
    try (RawServer proxy = new RawServer((socket, n) -> {
      write(socket, "HTTP/1.1 407 Proxy Authentication Required\r\n"
          + "Proxy-Authenticate: Basic realm=\"proxy\"\r\nContent-Length: 0\r\n\r\n");
      return false;
    })) {
      ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("localhost", proxy.url("/").getPort())));
      http.setConnectTimeout(connectTimeout);
      TransbankHttpApiException e = assertThrowsExactly(TransbankHttpApiException.class,
          () -> http.request(URI.create("https://webpay3gint.transbank.cl/proxied").toURL(), POST, "{}"));
      assertEquals(407, e.getCode());
      assertEquals("Could not obtain a response message from Webpay API", e.getMessage());
      assertTrue(proxy.requests.get(0).startsWith("CONNECT webpay3gint.transbank.cl:443 "), proxy.requests.get(0));
    } finally {
      ProxySelector.setDefault(original);
      synchronized (http.clients) {
        HttpClient client = http.clients.remove(connectTimeout);
        if (client != null) client.shutdown();
      }
    }
  }

  @Test
  void refusedConnectionAndUnknownHostKeep621Exceptions() throws Exception {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    ConnectException refused = assertThrowsExactly(ConnectException.class,
        () -> http.request(URI.create("http://localhost:" + closedPort + "/x").toURL(), POST, "{}"));
    assertEquals("Connection refused (connect failed)", refused.getMessage());
    assertTrue(refused.getCause() instanceof ConnectException, String.valueOf(refused.getCause()));

    UnknownHostException unknown = assertThrowsExactly(UnknownHostException.class,
        () -> http.request(URI.create("http://nohost.invalid/x").toURL(), POST, "{}"));
    assertEquals("nohost.invalid", unknown.getMessage());
    assertTrue(unknown.getCause() instanceof ConnectException, String.valueOf(unknown.getCause()));
  }

  @Test
  void unwrapMapsHttpClientExceptionsTo621Ones() {
    HttpConnectTimeoutException connectTimeout = new HttpConnectTimeoutException("HTTP connect timed out");
    IOException mapped = HttpUtilImpl.unwrap(connectTimeout, "host");
    assertEquals(SocketTimeoutException.class, mapped.getClass());
    assertEquals("Connect timed out", mapped.getMessage());
    assertSame(connectTimeout, mapped.getCause());

    SSLHandshakeException handshake = new SSLHandshakeException("bad certificate");
    mapped = HttpUtilImpl.unwrap(handshake, "host");
    assertEquals(IOException.class, mapped.getClass());
    assertEquals("SSL error", mapped.getMessage());
    assertSame(handshake, mapped.getCause());

    ConnectException unresolved = (ConnectException) new ConnectException().initCause(new UnresolvedAddressException());
    mapped = HttpUtilImpl.unwrap(unresolved, "nohost.invalid");
    assertEquals(UnknownHostException.class, mapped.getClass());
    assertEquals("nohost.invalid", mapped.getMessage());
    assertSame(unresolved, mapped.getCause());

    ConnectException closed = (ConnectException) new ConnectException().initCause(new ClosedChannelException());
    mapped = HttpUtilImpl.unwrap(closed, "host");
    assertEquals(ConnectException.class, mapped.getClass());
    assertEquals("Connection refused (connect failed)", mapped.getMessage());
    assertSame(closed, mapped.getCause());

    ConnectException other = new ConnectException("Connection refused");
    assertCopied(ConnectException.class, "Connection refused", other, HttpUtilImpl.unwrap(other, "host"));

    IOException eof = new IOException("HTTP/1.1 header parser received no bytes", new EOFException("EOF reached"));
    mapped = HttpUtilImpl.unwrap(eof, "host");
    assertEquals(SocketException.class, mapped.getClass());
    assertEquals("Unexpected end of file from server", mapped.getMessage());
    assertSame(eof, mapped.getCause());

    SocketException reset = new SocketException("Connection reset");
    assertCopied(SocketException.class, "Connection reset", reset, HttpUtilImpl.unwrap(new IOException(reset), "host"));

    NoRouteToHostException noRoute = new NoRouteToHostException("No route to host (connect failed)");
    ConnectException wrapped = (ConnectException) new ConnectException(noRoute.getMessage()).initCause(noRoute);
    assertCopied(NoRouteToHostException.class, "No route to host (connect failed)", noRoute,
        HttpUtilImpl.unwrap(wrapped, "host"));

    IOException plain = new IOException("plain");
    assertCopied(IOException.class, "plain", plain, HttpUtilImpl.unwrap(plain, "host"));
    Exception checked = new Exception();
    assertSame(checked, HttpUtilImpl.unwrap(checked, "host").getCause());
  }

  @Test
  void connectionDroppedBeforeResponseIsNotResent() throws Exception {
    for (RequestMethod method : RequestMethod.values()) {
      assertDropped(method, (socket, n) -> false, "Unexpected end of file from server");
      assertDropped(method, (socket, n) -> reset(socket), "Connection reset");
    }
  }

  @Test
  void reusedConnectionClosedOnRequestIsNotResent() throws Exception {
    for (RequestMethod method : RequestMethod.values()) {
      try (RawServer server = new RawServer((socket, n) -> n == 0 && ok(socket, "{}"))) {
        http.request(server.url("/reuse"), method, "null");
        if (method == GET) {
          assertEquals("{}", http.request(server.url("/reuse"), method, "null"));
          assertEquals(3, server.requests.size(), method.name());
        } else {
          SocketException e = assertThrowsExactly(SocketException.class,
              () -> http.request(server.url("/reuse"), method, "null"), method.name());
          assertEquals("Unexpected end of file from server", e.getMessage(), method.name());
          assertEquals(2, server.requests.size(), method.name());
        }
      }
    }
  }

  @Test
  void responseCutAfterHeadersIsNotRetriedAndKeeps621Result() throws Exception {
    String head = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n";
    for (RequestMethod method : RequestMethod.values()) {
      assertCut(method, (socket, n) -> {
        write(socket, head + "{\"status\":");
        return false;
      });
      assertCut(method, (socket, n) -> {
        write(socket, head + "{\"status\":");
        sleep(200);
        return reset(socket);
      });
      try (RawServer server = new RawServer((socket, n) -> {
        write(socket, head);
        return false;
      })) {
        assertNull(http.request(server.url("/cut"), method, "null"), method.name());
        assertEquals(1, server.requests.size(), method.name());
      }
    }
  }

  private void assertDropped(RequestMethod method, RawServer.Reply reply, String message) throws Exception {
    try (RawServer server = new RawServer(reply)) {
      SocketException e = assertThrowsExactly(SocketException.class,
          () -> http.request(server.url("/drop"), method, "null"), method.name());
      assertEquals(message, e.getMessage(), method.name());
      assertCallerStack(e);
      assertEquals(method == GET ? 2 : 1, server.requests.size(), method.name());
    }
  }

  static void assertCopied(Class<?> type, String message, Throwable original, IOException mapped) {
    assertEquals(type, mapped.getClass());
    assertEquals(message, mapped.getMessage());
    assertSame(original, mapped.getCause());
  }

  static Throwable rootCause(Throwable e) {
    while (e.getCause() != null) e = e.getCause();
    return e;
  }

  static void assertCallerStack(Throwable e) {
    assertTrue(Arrays.stream(e.getStackTrace()).anyMatch(f -> f.getClassName().equals(HttpUtilImplTest.class.getName())),
        () -> e + " has no caller frame: " + Arrays.toString(e.getStackTrace()));
  }

  private void assertCut(RequestMethod method, RawServer.Reply reply) throws Exception {
    try (RawServer server = new RawServer(reply)) {
      assertThrows(JsonSyntaxException.class, () -> http.request(server.url("/cut"), method, "null"), method.name());
      assertEquals(1, server.requests.size(), method.name());
    }
  }

  private void assertHttpError(int status, String body, String message) throws Exception {
    mockServer.reset();
    HttpResponse response = response().withStatusCode(status);
    mockServer.when(request()).respond(body == null ? response : response.withBody(body));

    TransbankHttpApiException e = assertThrows(TransbankHttpApiException.class,
        () -> http.request(mockUrl("/error"), POST, "{}"));
    assertEquals(status, e.getCode());
    assertEquals(message, e.getMessage());
  }

  private static URL mockUrl(String path) throws MalformedURLException {
    return URI.create("http://localhost:" + mockServer.getPort() + path).toURL();
  }

  private String capture(RequestMethod method, String query, Map<String, String> headers) throws Exception {
    try (RawServer server = new RawServer((socket, n) -> ok(socket, "{}"))) {
      http.request(server.url("/path"), method, query, headers);
      return server.requests.get(0);
    }
  }

  static List<String> header(String request, String name) {
    return request.lines().skip(1).takeWhile(line -> !line.isEmpty())
        .filter(line -> line.regionMatches(true, 0, name + ":", 0, name.length() + 1))
        .map(line -> line.substring(name.length() + 1).trim())
        .toList();
  }

  static List<String> captureLogs(Executable action) throws Throwable {
    Logger logger = Logger.getLogger(HttpUtilImpl.class.getName());
    SimpleFormatter formatter = new SimpleFormatter();
    List<String> messages = new CopyOnWriteArrayList<>();
    Handler handler = new Handler() {
      @Override public void publish(LogRecord logRecord) { messages.add(formatter.formatMessage(logRecord)); }
      @Override public void flush() {
        // messages are stored as they are published; nothing is buffered
      }
      @Override public void close() {
        // holds no resources
      }
    };
    Level previous = logger.getLevel();
    handler.setLevel(Level.FINE);
    logger.setLevel(Level.FINE);
    logger.addHandler(handler);
    try {
      action.execute();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previous);
    }
    return messages;
  }

  static boolean ok(Socket socket, String body) throws IOException {
    write(socket, String.format(OK_HEAD, body.getBytes(UTF_8).length) + body);
    return true;
  }

  static boolean reset(Socket socket) throws IOException {
    socket.setSoLinger(true, 0);
    return false;
  }

  static void write(Socket socket, String text) throws IOException {
    socket.getOutputStream().write(text.getBytes(UTF_8));
    socket.getOutputStream().flush();
  }

  /** Stalls the fake server's thread; tests never wait on it, the client times out or reads first. */
  static void sleep(long millis) {
    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(millis));
  }

  static final class RawServer implements AutoCloseable {

    interface Reply {
      boolean send(Socket socket, int requestOnConnection) throws IOException;
    }

    private static final Pattern CONTENT_LENGTH = Pattern.compile("(?im)^content-length:\\s*(\\d+)");

    final List<String> requests = new CopyOnWriteArrayList<>();
    private final ServerSocket server;

    RawServer(Reply reply) throws IOException {
      server = new ServerSocket(0);
      Thread acceptor = new Thread(() -> {
        try {
          while (true) {
            Socket socket = server.accept();
            Thread worker = new Thread(() -> serve(socket, reply));
            worker.setDaemon(true);
            worker.start();
          }
        } catch (IOException closed) {
          // close() shut the server socket: stop accepting
        }
      });
      acceptor.setDaemon(true);
      acceptor.start();
    }

    URL url(String path) throws MalformedURLException {
      return URI.create("http://localhost:" + server.getLocalPort() + path).toURL();
    }

    private void serve(Socket socket, Reply reply) {
      try (socket) {
        InputStream in = socket.getInputStream();
        for (int n = 0; ; n++) {
          String request = read(in);
          if (request == null) return;
          requests.add(request);
          if (!reply.send(socket, n)) return;
        }
      } catch (IOException ignored) {
        // the client hung up or a reply reset the socket: nothing left to serve
      }
    }

    private static String read(InputStream in) throws IOException {
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      String end = "\r\n\r\n";
      for (int matched = 0; matched < end.length(); ) {
        int b = in.read();
        if (b < 0) return null;
        head.write(b);
        matched = b == end.charAt(matched) ? matched + 1 : (b == '\r' ? 1 : 0);
      }
      String text = head.toString(UTF_8);
      Matcher length = CONTENT_LENGTH.matcher(text);
      byte[] body = length.find() ? in.readNBytes(Integer.parseInt(length.group(1))) : new byte[0];
      return text + new String(body, UTF_8);
    }

    @Override
    public void close() throws IOException {
      server.close();
    }
  }
}
