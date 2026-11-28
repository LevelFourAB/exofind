package se.l4.exofind.engine.api.routing;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Locale;
import java.util.Set;

import se.l4.exofind.engine.Indexes;
import se.l4.exofind.engine.NodeState;
import se.l4.exofind.engine.index.IndexName;
import se.l4.exofind.engine.index.state.IndexerOwnership;
import se.l4.exofind.engine.index.state.IndexerUnavailableException;
import se.l4.exofind.engine.index.state.IndexerUnreachableException;
import se.l4.exofind.engine.metrics.Meters;
import se.l4.exofind.engine.metrics.RequestMetrics;
import jakarta.annotation.Priority;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

/**
 * Passes requests only an index's writer serves along to it, so a caller can
 * send every request to any node without knowing which node writes which
 * index.
 *
 * <p>Where a request runs is declared on the endpoint with {@link ServedBy},
 * checked here in one place for the same reason permissions are: a mutating
 * endpoint that does not say is refused rather than served, because one that
 * forgot would quietly write on a node that should have passed the request
 * along. Which index a request is about is read from the {@code name} path
 * parameter, the way {@code AuthFilter} reads it. The request is forwarded
 * as it arrived - method, body and headers, the caller's own credential
 * included, so the node serving it decides for itself whether the caller may
 * make it and forwarding grants nothing.
 *
 * <p>An index nothing writes - just created, or its writer just died - is
 * claimed by this node on the spot when it competes for indexes, so the
 * write that found no writer is what appoints one. A node that does not
 * compete forwards such a write to a candidate that does. Only an index the
 * deployment holds appoints a writer this way; a write naming one it does
 * not - unless the endpoint says it may create it - is served where it
 * lands, so the answer is the endpoint's 404 rather than a claim on a name
 * that does not exist. An endpoint that may create still cannot create a
 * name pinned to a generation, such as {@code books@2}, because the index it
 * belongs to has to exist first.
 *
 * <p>A forwarded request is marked, and one that arrives marked at a node
 * that still cannot serve it is refused instead of forwarded again. Answers
 * about who writes an index lag reality by a short while, so two nodes could
 * otherwise pass a request between each other until one of them noticed. One
 * hop spends the lag; the caller retries against fresher answers.
 *
 * <p>Runs after {@code AuthFilter}, so nothing is forwarded for a caller this
 * node would not even let in.
 */
@Provider
@Priority(Priorities.AUTHORIZATION)
public class IndexerForwardFilter implements ContainerRequestFilter {
	/**
	 * The methods whose requests carry a body when nothing framed one, for
	 * deciding what to send on to the indexer. A body on any other method is
	 * framed by a header or is not read by the endpoint serving it.
	 */
	private static final Set<String> METHODS_WITH_BODY = Set.of(
		HttpMethod.POST,
		HttpMethod.PUT,
		HttpMethod.PATCH
	);

	@Context
	ResourceInfo resourceInfo;

	private final NodeState nodeState;
	private final IndexerOwnership ownership;
	private final Indexes indexes;
	private final RequestMetrics metrics;
	private final PeerForwarder forwarder;

	public IndexerForwardFilter(
		NodeState nodeState,
		IndexerOwnership ownership,
		Indexes indexes,
		RequestMetrics metrics,
		PeerForwarder forwarder
	) {
		this.nodeState = nodeState;
		this.ownership = ownership;
		this.indexes = indexes;
		this.metrics = metrics;
		this.forwarder = forwarder;
	}

	@Override
	public void filter(ContainerRequestContext request) throws IOException {
		var method = resourceInfo.getResourceMethod();
		if(method == null) {
			// Nothing was matched, so there is nothing to say where it runs
			return;
		}

		if(isRead(request.getMethod())) {
			// Reads are always served where they land
			return;
		}

		var servedBy = method.getAnnotation(ServedBy.class);
		if(servedBy == null) {
			throw new IllegalStateException(
				"Endpoint " + method.getDeclaringClass().getName() + "#" + method.getName()
					+ " does not say which node serves it, so it cannot be served. Annotate"
					+ " it with @ServedBy"
			);
		}

		if(servedBy.value() == ServedBy.Node.ANY_NODE) {
			return;
		}

		var parameter = request.getUriInfo().getPathParameters()
			.getFirst(ServedBy.INDEX_PARAMETER);
		if(parameter == null) {
			throw new IllegalStateException(
				"Endpoint " + method.getDeclaringClass().getName() + "#" + method.getName()
					+ " is served by the node writing an index but has no `"
					+ ServedBy.INDEX_PARAMETER + "` path parameter naming which"
			);
		}

		// Ownership is held by name; every generation of it is written together
		var requested = IndexName.parse(parameter);
		var index = requested.index();

		if(nodeState.isIndexer(index)) {
			return;
		}

		/*
		 * Only an index the deployment holds is worth appointing a writer
		 * for. Without this, a retried write to a name that does not exist
		 * would claim and drop the name over and over, contending with the
		 * real coordination - the 404 the endpoint answers costs nothing. A
		 * request naming one generation creates a generation of an index that
		 * has to exist already, so the endpoint creating what it names says
		 * nothing about a pinned name.
		 */
		var exists = (servedBy.creates() && !requested.isPinned())
			|| indexes.getRegistered(index).isPresent();

		if(exists && ownership.tryClaim(index)) {
			/*
			 * Nothing wrote the index and now this node does - which is how
			 * the first write to a created index, and the first write after
			 * its writer died, appoints one instead of failing. The reopen
			 * the claim queued runs on another thread, so the writer this
			 * request needs is opened before the request goes on to use it.
			 */
			indexes.reopenForWriting(index);
			return;
		}

		if(!exists && !ownership.hasHolder(index)) {
			/*
			 * The deployment does not hold the index and nothing writes it,
			 * so it is served here for the endpoint's 404. An index created
			 * elsewhere a moment ago is not this case: its creation claimed
			 * it, so it has a holder even while this node's registry lags.
			 */
			return;
		}

		if(PeerForwarder.isForwarded(request)) {
			/*
			 * Already forwarded once and still nowhere it can be served, so
			 * whoever sent it here was working from an answer that has since
			 * gone stale. Refused rather than forwarded again - see the class
			 * doc.
			 */
			metrics.recordForward("stale");
			throw new IndexerUnavailableException();
		}

		var target = ownership.indexerAddress(index)
			.map(address -> forwarder.target(address, request.getUriInfo().getRequestUri()))
			.orElse(null);

		if(target == null) {
			metrics.recordForward("unavailable");
			throw new IndexerUnavailableException();
		}

		forward(request, target);
	}

	private static boolean isRead(String method) {
		return HttpMethod.GET.equals(method)
			|| HttpMethod.HEAD.equals(method)
			|| HttpMethod.OPTIONS.equals(method);
	}

	/**
	 * Send the request to the indexer and answer with whatever it answered.
	 */
	private void forward(ContainerRequestContext request, URI target) {
		Response response;
		try {
			response = forwarder.send(request, target, bodyOf(request));
		} catch(IOException e) {
			metrics.recordForward("unreachable");
			throw new IndexerUnreachableException(e);
		} catch(InterruptedException e) {
			Thread.currentThread().interrupt();
			metrics.recordForward("unreachable");
			throw new IndexerUnreachableException(e);
		}

		metrics.recordForward(Meters.OUTCOME_SUCCESS);
		request.abortWith(response);
	}

	/**
	 * The body of the request as something that can be sent again, streaming
	 * rather than held - a dataset arriving as newline delimited JSON passes
	 * through without this node holding more than a buffer of it.
	 */
	private static HttpRequest.BodyPublisher bodyOf(ContainerRequestContext request) {
		if(!hasBody(request)) {
			return HttpRequest.BodyPublishers.noBody();
		}

		var stream = request.getEntityStream();
		return HttpRequest.BodyPublishers.ofInputStream(() -> stream);
	}

	/**
	 * Whether the request carries a body. The framing headers answer it when
	 * they are there; without them the method does, because HTTP/2 frames a
	 * body without either header and a stream answers only by being consumed.
	 */
	private static boolean hasBody(ContainerRequestContext request) {
		var length = request.getHeaderString(HttpHeaders.CONTENT_LENGTH);
		if(length != null) {
			return !"0".equals(length.trim());
		}

		if(request.getHeaderString("Transfer-Encoding") != null) {
			return true;
		}

		return METHODS_WITH_BODY.contains(request.getMethod().toUpperCase(Locale.ROOT));
	}
}
