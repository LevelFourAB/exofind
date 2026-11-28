package se.l4.exofind.engine.api.routing;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.net.http.HttpRequest;
import java.util.Set;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import se.l4.exofind.engine.NodeState;
import se.l4.exofind.engine.api.v1alpha1.FreshnessTokens;
import se.l4.exofind.engine.errors.ValidationException;
import se.l4.exofind.engine.freshness.Freshness;
import se.l4.exofind.engine.freshness.FreshnessWaiter;
import se.l4.exofind.engine.index.IndexName;
import se.l4.exofind.engine.index.state.IndexerOwnership;
import se.l4.exofind.engine.logging.Log;
import se.l4.exofind.engine.metrics.Meters;
import se.l4.exofind.engine.metrics.RequestMetrics;
import jakarta.annotation.Priority;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

/**
 * Passes a read that carries a freshness token to the writer of the index
 * when this node is behind the commit the token names.
 *
 * <p>A node that does not write an index gets a commit only after the writer
 * pushed it and this node pulled it. A read that waits for that waits for the
 * commit timer of the writer, because a node that does not write cannot make
 * the writer commit. The writer can: it commits at once for a read that waits
 * on it. So a read that would wait goes to the writer, and the writer answers
 * it after one commit. The answer is the same kind of answer: it holds only
 * committed changes, and its freshness token is one any node reads.
 *
 * <p>The read stays on this node when this node writes the index, when this
 * node already holds the commit, when no node writes the index or the writer
 * gave no address, and when the read was forwarded once already. When the
 * writer cannot be reached the read stays on this node too, and waits for the
 * commit as it did before. Only the endpoints marked
 * {@link ForwardsLaggingReads} are passed along.
 *
 * <p>The token can be in the body, so this filter reads the body. It keeps at
 * most {@link #MAX_BUFFERED_BODY} bytes, and gives the endpoint the body as it
 * arrived. A larger body is served on this node.
 *
 * <p>Runs after {@code AuthFilter}, so nothing is forwarded for a caller this
 * node would not let in, and after {@code IndexerForwardFilter}.
 */
@Provider
@Priority(Priorities.AUTHORIZATION + 10)
public class FreshnessForwardFilter implements ContainerRequestFilter {
	private static final Log logger = Log.of(FreshnessForwardFilter.class);

	/**
	 * The largest body this filter reads to find a token. A search body is a
	 * few kilobytes, and one that carries a vector of the largest dimension a
	 * field can have is well below this.
	 */
	static final int MAX_BUFFERED_BODY = 1024 * 1024;

	/**
	 * The methods of the reads whose body can carry a token.
	 */
	private static final Set<String> METHODS_WITH_BODY = Set.of(
		HttpMethod.POST,
		HttpMethod.PUT,
		HttpMethod.PATCH
	);

	private static final JsonFactory JSON = new JsonFactory();

	@Context
	ResourceInfo resourceInfo;

	private final NodeState nodeState;
	private final IndexerOwnership ownership;
	private final FreshnessWaiter waiter;
	private final RequestMetrics metrics;
	private final PeerForwarder forwarder;

	public FreshnessForwardFilter(
		NodeState nodeState,
		IndexerOwnership ownership,
		FreshnessWaiter waiter,
		RequestMetrics metrics,
		PeerForwarder forwarder
	) {
		this.nodeState = nodeState;
		this.ownership = ownership;
		this.waiter = waiter;
		this.metrics = metrics;
		this.forwarder = forwarder;
	}

	@Override
	public void filter(ContainerRequestContext request) throws IOException {
		var method = resourceInfo.getResourceMethod();
		if(method == null || !method.isAnnotationPresent(ForwardsLaggingReads.class)) {
			return;
		}

		if(PeerForwarder.isForwarded(request)) {
			return;
		}

		var name = request.getUriInfo().getPathParameters().getFirst(ServedBy.INDEX_PARAMETER);
		if(name == null) {
			return;
		}

		String index;
		try {
			index = IndexName.parse(name).index();
		} catch(ValidationException e) {
			// The endpoint answers with the error
			return;
		}

		if(nodeState.isIndexer(index)) {
			return;
		}

		var body = readBody(request);
		if(body.tooLarge()) {
			return;
		}

		Freshness freshness;
		try {
			freshness = FreshnessTokens.decode(
				tokenIn(body.bytes()),
				request.getHeaderString(FreshnessTokens.HEADER),
				name
			);
		} catch(ValidationException e) {
			// The endpoint answers with the error
			return;
		}

		if(!waiter.lagsBehind(name, freshness)) {
			return;
		}

		/*
		 * A candidate that would claim the index is no help: it holds no more
		 * than this node does. Only a node that writes the index can commit
		 * what the token names.
		 */
		if(!ownership.hasHolder(index)) {
			return;
		}

		var target = ownership.indexerAddress(index)
			.map(address -> forwarder.target(address, request.getUriInfo().getRequestUri()))
			.orElse(null);
		if(target == null) {
			return;
		}

		var publisher = body.bytes() == null
			? HttpRequest.BodyPublishers.noBody()
			: HttpRequest.BodyPublishers.ofByteArray(body.bytes());

		try {
			var response = forwarder.send(request, target, publisher);
			metrics.recordReadForward(Meters.OUTCOME_SUCCESS);
			request.abortWith(response);
		} catch(IOException e) {
			/*
			 * The read is served here and waits for the commit the way it
			 * would have without the writer. The writer that cannot be reached
			 * cannot commit either, so the wait may run out.
			 */
			metrics.recordReadForward("unreachable");
			logger.atDebug()
				.addKeyValue("index", index)
				.addKeyValue("target", target.toString())
				.setCause(e)
				.log("Could not pass a read to the writer, waiting for the commit here");
		} catch(InterruptedException e) {
			Thread.currentThread().interrupt();
			metrics.recordReadForward("unreachable");
		}
	}

	/**
	 * The body of a request, read so that the endpoint still gets it.
	 *
	 * @param bytes
	 *   the body, or {@code null} for a request that has none and for a body
	 *   that is too large
	 * @param tooLarge
	 *   whether the body is larger than {@link #MAX_BUFFERED_BODY}
	 */
	private record Body(byte[] bytes, boolean tooLarge) {
		static final Body NONE = new Body(null, false);
	}

	/**
	 * Read the body of the request and give the endpoint a stream that
	 * returns the same bytes.
	 */
	private static Body readBody(ContainerRequestContext request) throws IOException {
		if(!METHODS_WITH_BODY.contains(request.getMethod()) || !request.hasEntity()) {
			return Body.NONE;
		}

		var stream = request.getEntityStream();
		var read = stream.readNBytes(MAX_BUFFERED_BODY + 1);
		if(read.length > MAX_BUFFERED_BODY) {
			request.setEntityStream(new SequenceInputStream(new ByteArrayInputStream(read), stream));
			return new Body(null, true);
		}

		request.setEntityStream(new ByteArrayInputStream(read));
		return new Body(read, false);
	}

	/**
	 * Find the token at {@code freshness.atLeast} in a JSON body, without
	 * reading the rest of the body into objects.
	 *
	 * @return
	 *   the token, or {@code null} when the body has none or is not JSON. The
	 *   endpoint answers a body that is not valid
	 */
	static String tokenIn(byte[] body) {
		if(body == null || body.length == 0) {
			return null;
		}

		try(var parser = JSON.createParser(body)) {
			if(parser.nextToken() != JsonToken.START_OBJECT) {
				return null;
			}

			while(parser.nextToken() == JsonToken.FIELD_NAME) {
				var field = parser.currentName();
				var value = parser.nextToken();
				if("freshness".equals(field) && value == JsonToken.START_OBJECT) {
					return atLeastIn(parser);
				}

				parser.skipChildren();
			}

			return null;
		} catch(IOException e) {
			return null;
		}
	}

	private static String atLeastIn(JsonParser parser) throws IOException {
		while(parser.nextToken() == JsonToken.FIELD_NAME) {
			var field = parser.currentName();
			var value = parser.nextToken();
			if("atLeast".equals(field) && value == JsonToken.VALUE_STRING) {
				return parser.getText();
			}

			parser.skipChildren();
		}

		return null;
	}
}
