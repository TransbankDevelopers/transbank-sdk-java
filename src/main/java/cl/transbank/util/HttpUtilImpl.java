package cl.transbank.util;

import static cl.transbank.util.HttpUtil.RequestMethod.GET;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import cl.transbank.common.ApiConstants;
import cl.transbank.webpay.exception.TransbankHttpApiException;
import cl.transbank.webpay.exception.WebpayException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLException;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;

/**
 * This class provides utility methods for HTTP requests.
 */
public class HttpUtilImpl implements HttpUtil {

  private static final Logger logger = Logger.getLogger(HttpUtilImpl.class.getName());

  private static final String ERROR_MESSAGE = "error_message";
  private static final String GET_DEFAULT_ACCEPT = "*/*";
  private static final String USER_AGENT = Optional.ofNullable(System.getProperty("http.agent"))
    .map(agent -> agent + " ")
    .orElse("") + "Java/" + System.getProperty("java.version");

  private static final HttpUtilImpl INSTANCE = new HttpUtilImpl();

  @Setter
  @Getter(AccessLevel.PRIVATE)
  private JsonUtil jsonUtil = JsonUtilImpl.getInstance();

  private int connectTimeout = ApiConstants.REQUEST_TIMEOUT;
  private int readTimeout = ApiConstants.REQUEST_TIMEOUT;

  static final int MAX_CLIENTS = 4;
  final Map<Integer, HttpClient> clients = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<Integer, HttpClient> eldest) {
      if (size() <= MAX_CLIENTS) return false;
      eldest.getValue().shutdown();
      return true;
    }
  };

  public void setConnectTimeout(int connectTimeout) {
    this.connectTimeout = connectTimeout;
  }

  public void setReadTimeout(int readTimeout) {
    this.readTimeout = readTimeout;
  }

  /**
   * Sends a HTTP request and returns the response.
   * This method uses the provided URL, request method, request body, headers, and response type to send the request.
   */
  public <T> T request(
    @NonNull URL url,
    RequestMethod method,
    Object request,
    Map<String, String> headers,
    Class<T> clazz
  ) throws IOException, WebpayException {
    final String jsonIn = getJsonUtil().jsonEncode(request);
    final String jsonOut = request(url, method, jsonIn, headers);
    if (clazz==null || jsonOut==null)
      return null;
    return getJsonUtil().jsonDecode(jsonOut, clazz);
  }

  public <T> List<T> requestList(
    @NonNull URL url,
    RequestMethod method,
    Object request,
    Map<String, String> headers,
    Class<T[]> clazz
  ) throws IOException, WebpayException {
    final String jsonIn = getJsonUtil().jsonEncode(request);
    final String jsonOut = request(url, method, jsonIn, headers);
    return getJsonUtil().jsonDecodeToList(jsonOut, clazz);
  }

  /**
   * Sends a HTTP request and returns the response.
   * This method uses the provided URL, request method, request body, and response type to send the request.
   * It uses default headers.
   */
  public String request(@NonNull URL url, RequestMethod method, String query)
    throws IOException, WebpayException {
    return request(
      url,
      method,
      query,
      (ContentType) null,
      (Map<String, String>) null
    );
  }

  /**
   * Sends a HTTP request and returns the response.
   * This method uses the provided URL, request method, and response type to send the request.
   * It uses default headers and does not send a request body.
   */
  public String request(
    @NonNull URL url,
    RequestMethod method,
    String query,
    ContentType contentType
  ) throws IOException, WebpayException {
    return request(url, method, query, contentType, null);
  }

  /**
   * Sends a HTTP request and returns the response.
   * This method uses the provided URL, request method, and response type to send the request.
   * It uses default headers and a default request body.
   */
  public String request(
    @NonNull URL url,
    RequestMethod method,
    String query,
    Map<String, String> headers
  ) throws IOException, WebpayException {
    return request(url, method, query, null, headers);
  }

  /**
   * Sends a HTTP request and returns the response.
   * This method uses the provided URL to send the request.
   * It uses a default request method, default headers, a default response type, and does not send a request body.
   */
  public String request(
    @NonNull URL url,
    RequestMethod method,
    String query,
    ContentType contentType,
    Map<String, String> headers
  ) throws IOException, WebpayException {
    if (null == method) method = GET;
    if (null == contentType) contentType = ContentType.JSON;

    logRequestDetails(url, method, headers, query);
    final int connect = connectTimeout;
    final int read = readTimeout;
    if (connect < 0 || read < 0) throw new IllegalArgumentException(
      "timeouts can't be negative"
    );

    HttpRequest.Builder builder;
    try {
      builder = switch (method) {
        case GET -> HttpRequest.newBuilder(new URI(formatUrl(url.toString(), query)))
          .GET()
          .setHeader("Accept", GET_DEFAULT_ACCEPT);
        case POST, PUT, DELETE -> HttpRequest.newBuilder(url.toURI())
          .method(method.name(), BodyPublishers.ofString(query, UTF_8))
          .setHeader("Accept-Charset", UTF_8.name())
          .setHeader("Accept", "application/json")
          .setHeader("Content-Type", contentType.getContentType() + ";charset=utf-8")
          .setHeader("Cache-Control", "no-cache")
          .setHeader("Pragma", "no-cache");
      };
    } catch (URISyntaxException | IllegalArgumentException e) {
      throw new IOException("Invalid request URL: " + url, e);
    }
    builder.setHeader("User-Agent", USER_AGENT);
    if (null != headers) headers.forEach((key, value) ->
      builder.setHeader(key, value == null ? "" : value)
    );

    PartialBody response = send(connect, builder.build(), read);
    int responseCode = response.statusCode;
    logger.log(Level.FINE, "HTTP Response Code : {0}", responseCode);

    String body = response.body.join();
    String responseBody = body.isEmpty() ? null : body;
    handleResponse(responseCode, responseBody, responseCode < 200 || responseCode >= 300);
    return responseBody;
  }

  private CompletableFuture<HttpResponse<String>> submit(
    int connectTimeout,
    HttpRequest request,
    BodyHandler<String> handler
  ) {
    synchronized (clients) {
      return client(connectTimeout).sendAsync(request, handler);
    }
  }

  private HttpClient client(int connectTimeout) {
    return clients.computeIfAbsent(connectTimeout, timeout -> {
      HttpClient.Builder builder = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL);
      if (timeout > 0) builder.connectTimeout(Duration.ofMillis(timeout));
      Authenticator authenticator = Authenticator.getDefault();
      if (authenticator != null) builder.authenticator(authenticator);
      return builder.build();
    });
  }

  private PartialBody send(int connectTimeout, HttpRequest request, int readTimeout)
    throws IOException {
    AtomicReference<PartialBody> partial = new AtomicReference<>();
    CompletableFuture<HttpResponse<String>> future = submit(connectTimeout, request, info -> {
      PartialBody body = new PartialBody(info.statusCode());
      partial.set(body);
      return body;
    });
    try {
      HttpResponse<String> response = readTimeout > 0 ? future.get(readTimeout, MILLISECONDS) : future.get();
      PartialBody body = partial.get();
      if (body == null) {
        body = new PartialBody(response.statusCode());
        body.onComplete();
      }
      return body;
    } catch (TimeoutException e) {
      future.cancel(true);
      throw timeout("Read timed out", e);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw (InterruptedIOException) new InterruptedIOException(e.getMessage()).initCause(e);
    } catch (ExecutionException e) {
      PartialBody body = partial.get();
      if (body != null && body.body.isDone()) return body;
      Throwable cause = e.getCause();
      if (cause instanceof Error err) throw err;
      throw unwrap(cause, request.uri().getHost());
    }
  }

  static IOException unwrap(Throwable cause, String host) {
    if (cause instanceof HttpConnectTimeoutException) return timeout("Connect timed out", cause);
    if (cause instanceof SSLException) return new IOException("SSL error", cause);
    if (cause instanceof ConnectException ce && ce.getMessage() == null) {
      if (ce.getCause() instanceof UnresolvedAddressException)
        return (UnknownHostException) new UnknownHostException(host).initCause(ce);
      if (ce.getCause() instanceof ClosedChannelException)
        return (ConnectException) new ConnectException("Connection refused (connect failed)").initCause(ce);
    }
    if (cause instanceof IOException io) {
      if (io.getCause() instanceof SocketException se) return onCallerThread(se);
      if (io.getCause() instanceof EOFException)
        return (SocketException) new SocketException("Unexpected end of file from server").initCause(io);
      return onCallerThread(io);
    }
    return new IOException(cause);
  }

  private static IOException onCallerThread(IOException e) {
    IOException copy = switch (e) {
      case ConnectException ce -> new ConnectException(ce.getMessage());
      case NoRouteToHostException nr -> new NoRouteToHostException(nr.getMessage());
      case SocketException se -> new SocketException(se.getMessage());
      default -> new IOException(e.getMessage());
    };
    copy.initCause(e);
    return copy;
  }

  private static SocketTimeoutException timeout(String message, Throwable cause) {
    return (SocketTimeoutException) new SocketTimeoutException(message).initCause(cause);
  }

  private static final class PartialBody implements BodySubscriber<String> {

    private final int statusCode;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final CompletableFuture<String> body = new CompletableFuture<>();

    PartialBody(int statusCode) {
      this.statusCode = statusCode;
    }

    @Override
    public CompletionStage<String> getBody() {
      return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      for (ByteBuffer item : items) {
        byte[] chunk = new byte[item.remaining()];
        item.get(chunk);
        bytes.write(chunk, 0, chunk.length);
      }
    }

    @Override
    public void onError(Throwable error) {
      body.complete(bytes.toString(UTF_8));
    }

    @Override
    public void onComplete() {
      body.complete(bytes.toString(UTF_8));
    }
  }

  private void logRequestDetails(
    URL url,
    RequestMethod method,
    Map<String, String> headers,
    String query
  ) {
    logger.log(Level.FINE, "HTTP URL : {0}", url);
    logger.log(Level.FINE, "HTTP Method : {0}", method);

    if (null != headers) {
      for (String key : headers.keySet()) {
        if (!StringUtils.isEmpty(key)) {
          String value = headers.get(key);

          if (key.equalsIgnoreCase("Tbk-Api-Key-Secret")) {
            value = "NOT DISPLAYED BY SECURITY REASON";
          }

          logger.log(
            Level.FINE,
            "HTTP Header [{0}] : {1}",
            new Object[] { key, value }
          );
        }
      }
    }

    logger.log(Level.FINE, "HTTP Request Query : {0}", query);
  }

  private void handleResponse(
    int responseCode,
    String responseBody,
    boolean isHttpErrorCode
  ) throws WebpayException {
    if (isHttpErrorCode) {
      Object errorMessage =
        "Could not obtain a response message from Webpay API";
      if (responseBody != null) {
        final Map<?, ?> errorMap = getJsonUtil().jsonDecode(responseBody, HashMap.class);
        errorMessage = errorMap.get(ERROR_MESSAGE);
      }

      if (null == errorMessage) errorMessage =
        "Unspecified message by Webpay API";
      throw new TransbankHttpApiException(
        responseCode,
        errorMessage.toString()
      );
    }

    if (responseBody != null && !responseBody.trim().startsWith("[")) {
      final Map<?, ?> tempMap = getJsonUtil().jsonDecode(responseBody, HashMap.class);
      if (tempMap.get(ERROR_MESSAGE) != null) {
        throw new WebpayException(tempMap.get(ERROR_MESSAGE).toString());
      }
    }
  }

  private String formatUrl(String url, String query) {
    if (null == query || query.isBlank()) return url;

    String separator = url.contains("?") ? "&" : "?";
    return url + separator + query;
  }

  private HttpUtilImpl() {
    super();
  }

  /**
   * Returns the singleton instance of HttpUtilImpl.
   * @return The singleton instance of HttpUtilImpl.
   */
  public static HttpUtilImpl getInstance() {
    return INSTANCE;
  }
}
