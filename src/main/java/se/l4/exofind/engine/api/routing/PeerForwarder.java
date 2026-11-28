package se.l4.exofind.engine.api.routing;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

import se.l4.exofind.engine.logging.Log;
import jakarta.inject.Singleton;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

/**
 * Sends a request that arrived at this node to another node and turns the
 * answer of that node into the answer of the request.
 *
 * <p>The request goes on as it arrived: the method, the body and the headers,
 * with the credential of the caller. So the node that serves it decides for
 * itself whether the caller may make it, and forwarding grants nothing. Each
 * forwarded request carries {@link #FORWARDED_HEADER}, so that the node that
 * receives it serves it or refuses it, and does not send it on again.
 *
 * <p>Safe for concurrent use.
 */
@Singleton
public class PeerForwarder {
	private static final Log logger = Log.of(PeerForwarder.class);

	/**
	 * Header marking a request as already forwarded once.
	 */
	public static final String FORWARDED_HEADER = "X-Exofind-Forwarded";

	/**
	 * How long connecting to the other node may take before it is considered
	 * unreachable. Only the connection - a request that is streaming a large
	 * body is given whatever time it needs, the same as it would be given
	 * arriving at the other node directly.
	 */
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

	/**
	 * Request headers that describe the connection to this node rather than
	 * the request, and stay on it instead of being forwarded. The client
	 * sending the forwarded request supplies its own.
	 */
	private static final Set<String> CONNECTION_REQUEST_HEADERS = Set.of(
		"host",
		"connection",
		"content-length",
		"transfer-encoding",
		"expect",
		"upgrade",
		"te",
		"keep-alive",
		"trailer",
		"via",
		"proxy-authorization",
		"proxy-connection"
	);

	/**
	 * Response headers that describe the connection to the other node rather
	 * than the response, and are not relayed. This node's own server supplies
	 * its own framing, and its own date.
	 */
	private static final Set<String> CONNECTION_RESPONSE_HEADERS = Set.of(
		"connection",
		"content-length",
		"transfer-encoding",
		"keep-alive",
		"trailer",
		"upgrade",
		"te",
		"via",
		"date",
		"server",
		"proxy-authenticate"
	);

	private final HttpClient client;

	public PeerForwarder() {
		/*
		 * Pinned to HTTP/1.1 rather than negotiating: the JDK client would
		 * otherwise try to upgrade cleartext connections, and a body that is
		 * being streamed through has nothing to gain from the attempt.
		 */
		this.client = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.followRedirects(HttpClient.Redirect.NEVER)
			.connectTimeout(CONNECT_TIMEOUT)
			.build();
	}

	/**
	 * Whether a request was forwarded to this node by another node.
	 *
	 * @param request
	 * @return
	 */
	public static boolean isForwarded(ContainerRequestContext request) {
		return request.getHeaderString(FORWARDED_HEADER) != null;
	}

	/**
	 * Point the request being served at another node: same path and query,
	 * with the scheme, host and port its address carries. An address without
	 * a port means the default port of its scheme.
	 *
	 * @param address
	 *   the address the other node gave in the leadership table
	 * @param requestUri
	 *   the URI of the request being served
	 * @return
	 *   the target, or {@code null} when the address cannot be resolved into
	 *   one
	 */
	public URI target(String address, URI requestUri) {
		try {
			var addressUri = URI.create(address);
			if(addressUri.getHost() == null) {
				/*
				 * Parses, but names no host to send to. An address without a
				 * scheme, such as `exofind-0:8080`, reads as a scheme and an
				 * opaque part, and a host with an underscore is not a host to
				 * the URI parser. Every write is refused until the address is
				 * fixed, so the reason has to reach the log.
				 */
				logger.atWarn()
					.addKeyValue("address", address)
					.log(
						"Indexer address cannot be forwarded to; it names no host, give it as"
							+ " scheme://host:port"
					);

				return null;
			}

			var builder = UriBuilder.fromUri(requestUri)
				.host(addressUri.getHost())
				.port(addressUri.getPort());

			if(addressUri.getScheme() != null) {
				builder.scheme(addressUri.getScheme());
			}

			return builder.build();
		} catch(IllegalArgumentException e) {
			logger.atWarn()
				.addKeyValue("address", address)
				.log("Indexer address cannot be forwarded to; " + e.getMessage());

			return null;
		}
	}

	/**
	 * Send the request to another node and get its answer as the answer of
	 * the request.
	 *
	 * @param request
	 *   the request being served
	 * @param target
	 *   where to send it, from {@link #target(String, URI)}
	 * @param body
	 *   the body to send
	 * @return
	 *   the answer of the other node, to abort the request with
	 * @throws IOException
	 *   if the other node could not be reached, or stopped answering before
	 *   it sent the status and the headers
	 * @throws InterruptedException
	 *   if the thread was interrupted while it waited for the answer
	 */
	public Response send(
		ContainerRequestContext request,
		URI target,
		HttpRequest.BodyPublisher body
	)
		throws IOException, InterruptedException
	{
		var outgoing = HttpRequest.newBuilder(target)
			.method(request.getMethod(), body);

		for(var header : request.getHeaders().entrySet()) {
			if(CONNECTION_REQUEST_HEADERS.contains(lower(header.getKey()))) {
				continue;
			}

			for(var value : header.getValue()) {
				outgoing.header(header.getKey(), value);
			}
		}

		outgoing.header(FORWARDED_HEADER, "true");

		var response = client.send(outgoing.build(), HttpResponse.BodyHandlers.ofInputStream());
		return relay(response, request.getUriInfo().getRequestUri());
	}

	/**
	 * Turn the answer of the other node into this request's response: same
	 * status, same body, same headers apart from the ones that describe the
	 * connection they arrived on.
	 */
	private static Response relay(HttpResponse<InputStream> response, URI requestUri) {
		var builder = Response.status(response.statusCode());

		for(var header : response.headers().map().entrySet()) {
			var name = lower(header.getKey());

			if(CONNECTION_RESPONSE_HEADERS.contains(name)) {
				continue;
			}

			for(var value : header.getValue()) {
				builder.header(
					header.getKey(),
					/*
					 * A Location the other node built points at itself, and
					 * what it points at is served by every node - so it is
					 * pointed back at the host the caller was already talking
					 * to.
					 */
					"location".equals(name) ? rewriteLocation(value, requestUri) : value
				);
			}
		}

		if(mayCarryBody(response.statusCode())) {
			builder.entity(response.body());
		} else {
			close(response.body());
		}

		return builder.build();
	}

	/**
	 * Whether a status allows a body at all - relaying one anyway would make
	 * this node frame a message its own server refuses to send.
	 */
	private static boolean mayCarryBody(int status) {
		return status != 204 && status != 205 && status != 304;
	}

	/**
	 * Point an absolute location at the host the caller reached, keeping the
	 * path the other node chose. A location that is not a URI with a host is
	 * passed through - relative ones already work from anywhere.
	 */
	private static String rewriteLocation(String location, URI requestUri) {
		try {
			var uri = URI.create(location);
			if(uri.getHost() == null) {
				return location;
			}

			return UriBuilder.fromUri(uri)
				.scheme(requestUri.getScheme())
				.host(requestUri.getHost())
				.port(requestUri.getPort())
				.build()
				.toString();
		} catch(IllegalArgumentException e) {
			return location;
		}
	}

	private static String lower(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

	private static void close(InputStream stream) {
		try {
			stream.close();
		} catch(IOException e) {
			// Nothing was going to be read from it
		}
	}
}
