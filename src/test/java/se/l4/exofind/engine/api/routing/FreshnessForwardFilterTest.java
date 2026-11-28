package se.l4.exofind.engine.api.routing;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import se.l4.exofind.engine.Indexes;
import se.l4.exofind.engine.NodeState;
import se.l4.exofind.engine.api.v1alpha1.FreshnessTokens;
import se.l4.exofind.engine.freshness.Freshness;
import se.l4.exofind.engine.freshness.FreshnessWaiter;
import se.l4.exofind.engine.index.Index;
import se.l4.exofind.engine.index.IndexName;
import se.l4.exofind.engine.index.settings.SearchSettings;
import se.l4.exofind.engine.index.state.IndexerOwnership;
import se.l4.exofind.engine.metrics.Meters;
import se.l4.exofind.engine.metrics.RequestMetrics;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

/**
 * Tests for when the freshness filter sends a read to the writer of the index,
 * and for what the endpoint gets when the read stays on this node.
 *
 * <p>The decision whether this node is behind comes from a real
 * {@link FreshnessWaiter} over a stand-in for the open generation. The
 * requests are built here. A read the filter sends goes to a stand-in writer
 * over a real connection, so the test checks the body and the headers that
 * the writer receives.
 */
public class FreshnessForwardFilterTest {
	/**
	 * Stands in for the resource methods, so the filter is tested against the
	 * annotation and not against one endpoint.
	 */
	static class Endpoints {
		@ForwardsLaggingReads
		public void search() {
		}

		public void notMarked() {
		}
	}

	private static final String ANSWERED_BY_WRITER = "{\"hits\": []}";

	private static final IndexName GENERATION = new IndexName("books", "1");

	HttpServer writer;
	ConcurrentLinkedQueue<Received> received;

	NodeState nodeState;
	IndexerOwnership ownership;
	Indexes indexes;
	Index open;
	SimpleMeterRegistry meters;
	FreshnessForwardFilter filter;

	/**
	 * A request as the stand-in writer received it.
	 */
	record Received(byte[] body, String freshnessHeader, String forwardedHeader) {
	}

	/**
	 * What the filter did with a request.
	 *
	 * @param response
	 *   the response the filter aborted the request with, or {@code null} when
	 *   it left the request to the endpoint
	 * @param entity
	 *   the body the endpoint reads, or {@code null} when the filter did not
	 *   replace the stream
	 */
	record Outcome(Response response, byte[] entity) {
	}

	@BeforeEach
	void setup() throws IOException {
		received = new ConcurrentLinkedQueue<>();

		writer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		writer.createContext("/", exchange -> {
			received.add(new Received(
				exchange.getRequestBody().readAllBytes(),
				exchange.getRequestHeaders().getFirst(FreshnessTokens.HEADER),
				exchange.getRequestHeaders().getFirst(PeerForwarder.FORWARDED_HEADER)
			));

			var body = ANSWERED_BY_WRITER.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		writer.start();

		nodeState = mock(NodeState.class);
		ownership = mock(IndexerOwnership.class);
		indexes = mock(Indexes.class);

		open = mock(Index.class);
		when(open.getId()).thenReturn(GENERATION.toString());
		when(indexes.findOpen("books")).thenReturn(Optional.of(open));

		var waiter = new FreshnessWaiter(indexes, mock(SearchSettings.class), Duration.ZERO);

		meters = new SimpleMeterRegistry();
		filter = new FreshnessForwardFilter(
			nodeState,
			ownership,
			waiter,
			new RequestMetrics(meters, false),
			new PeerForwarder()
		);
	}

	@AfterEach
	void cleanup() {
		writer.stop(0);
	}

	private String writerAddress() {
		return "http://127.0.0.1:" + writer.getAddress().getPort();
	}

	/**
	 * Let another node write {@code books} and give the address of the
	 * stand-in writer.
	 */
	private void writtenElsewhere() {
		when(ownership.hasHolder("books")).thenReturn(true);
		when(ownership.indexerAddress("books")).thenReturn(Optional.of(writerAddress()));
	}

	/**
	 * Let this node hold a commit of the open generation.
	 */
	private void holds(long commit) {
		when(open.visibleCommit()).thenReturn(commit);
	}

	private static String token(long commit) {
		return FreshnessTokens.encode(Freshness.ofCommit(GENERATION, commit));
	}

	private static String bodyWithToken(String token) {
		return "{\"query\": {\"match\": {\"text\": \"dune\"}}, \"freshness\": {\"atLeast\": \""
			+ token + "\"}}";
	}

	private static Method endpoint(String name) {
		try {
			return Endpoints.class.getMethod(name);
		} catch(NoSuchMethodException e) {
			throw new IllegalStateException(e);
		}
	}

	private double forwards(String outcome) {
		var counter = meters.find(Meters.READ_FORWARDED)
			.tag(Meters.TAG_OUTCOME, outcome)
			.counter();

		return counter == null ? 0 : counter.count();
	}

	private Outcome run(String endpoint, String body, String freshnessHeader) throws IOException {
		return run(
			endpoint,
			body == null ? null : body.getBytes(StandardCharsets.UTF_8),
			freshnessHeader,
			false
		);
	}

	/**
	 * Build a search request at one of the stand-in endpoints and run the
	 * filter over it.
	 *
	 * @param endpoint
	 *   name of the stand-in endpoint the request matched
	 * @param body
	 *   the body the request carries, or {@code null} for none
	 * @param freshnessHeader
	 *   the value of the freshness header, or {@code null} for none
	 * @param forwarded
	 *   whether the request carries the header of a forwarded request
	 */
	private Outcome run(String endpoint, byte[] body, String freshnessHeader, boolean forwarded)
		throws IOException {
		var resourceInfo = mock(ResourceInfo.class);
		when(resourceInfo.getResourceMethod()).thenReturn(endpoint(endpoint));
		filter.resourceInfo = resourceInfo;

		var parameters = new MultivaluedHashMap<String, String>();
		parameters.putSingle(ServedBy.INDEX_PARAMETER, "books");

		var uriInfo = mock(UriInfo.class);
		when(uriInfo.getPathParameters()).thenReturn(parameters);
		when(uriInfo.getRequestUri())
			.thenReturn(URI.create("http://localhost:8080/v1alpha1/indexes/books/search"));

		var headers = new MultivaluedHashMap<String, String>();
		if(freshnessHeader != null) {
			headers.putSingle(FreshnessTokens.HEADER, freshnessHeader);
		}
		if(forwarded) {
			headers.putSingle(PeerForwarder.FORWARDED_HEADER, "true");
		}

		var request = mock(ContainerRequestContext.class);
		when(request.getMethod()).thenReturn(body == null ? "GET" : "POST");
		when(request.getUriInfo()).thenReturn(uriInfo);
		when(request.getHeaders()).thenReturn(headers);
		when(request.getHeaderString(any())).thenAnswer(invocation -> headers.getFirst(invocation.getArgument(0)));
		when(request.hasEntity()).thenReturn(body != null);
		when(request.getEntityStream()).thenReturn(
			new ByteArrayInputStream(body == null ? new byte[0] : body)
		);

		var answered = new Response[1];
		doAnswer(invocation -> {
			answered[0] = invocation.getArgument(0);
			return null;
		}).when(request).abortWith(any());

		var entity = new byte[1][];
		doAnswer(invocation -> {
			InputStream stream = invocation.getArgument(0);
			entity[0] = stream.readAllBytes();
			return null;
		}).when(request).setEntityStream(any());

		filter.filter(request);

		return new Outcome(answered[0], entity[0]);
	}

	@Test
	public void aLaggingReadWithATokenInTheBodyGoesToTheWriter() throws IOException {
		writtenElsewhere();
		holds(1);

		var body = bodyWithToken(token(3));
		var outcome = run("search", body, null);

		assertThat(outcome.response(), is(notNullValue()));
		assertThat(outcome.response().getStatus(), is(200));

		var forwarded = received.poll();
		assertThat(forwarded, is(notNullValue()));
		assertThat(new String(forwarded.body(), StandardCharsets.UTF_8), is(body));
		assertThat(forwarded.forwardedHeader(), is(notNullValue()));

		assertThat(forwards(Meters.OUTCOME_SUCCESS), is(1.0));
	}

	@Test
	public void aLaggingReadWithATokenInTheHeaderGoesToTheWriter() throws IOException {
		writtenElsewhere();
		holds(1);

		var token = token(3);
		var outcome = run("search", null, token);

		assertThat(outcome.response(), is(notNullValue()));
		assertThat(outcome.response().getStatus(), is(200));

		var forwarded = received.poll();
		assertThat(forwarded, is(notNullValue()));
		assertThat(forwarded.body().length, is(0));
		assertThat(forwarded.freshnessHeader(), is(token));

		assertThat(forwards(Meters.OUTCOME_SUCCESS), is(1.0));
	}

	/**
	 * A node that does not have the generation open must pull it before it
	 * can answer, so the writer answers the read.
	 */
	@Test
	public void aReadOfAGenerationThisNodeHasNotOpenedGoesToTheWriter() throws IOException {
		writtenElsewhere();
		when(indexes.findOpen("books")).thenReturn(Optional.empty());

		var outcome = run("search", bodyWithToken(token(3)), null);

		assertThat(outcome.response(), is(notNullValue()));
		assertThat(received.poll(), is(notNullValue()));
	}

	@Test
	public void aReadThatIsCaughtUpStaysHereWithItsWholeBody() throws IOException {
		writtenElsewhere();
		holds(3);

		var body = bodyWithToken(token(3));
		var outcome = run("search", body, null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
		assertThat(outcome.entity(), is(notNullValue()));
		assertThat(new String(outcome.entity(), StandardCharsets.UTF_8), is(body));
	}

	@Test
	public void aReadWithoutATokenStaysHereWithItsWholeBody() throws IOException {
		writtenElsewhere();
		holds(1);

		var body = "{\"query\": {\"match\": {\"text\": \"dune\"}}}";
		var outcome = run("search", body, null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
		assertThat(new String(outcome.entity(), StandardCharsets.UTF_8), is(body));
	}

	@Test
	public void anEndpointThatIsNotMarkedIsNotForwarded() throws IOException {
		writtenElsewhere();
		holds(1);

		var outcome = run("notMarked", bodyWithToken(token(3)), null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadThatWasForwardedOnceIsNotForwardedAgain() throws IOException {
		writtenElsewhere();
		holds(1);

		var outcome = run(
			"search",
			bodyWithToken(token(3)).getBytes(StandardCharsets.UTF_8),
			null,
			true
		);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadOnTheWriterStaysOnTheWriter() throws IOException {
		writtenElsewhere();
		holds(1);
		when(nodeState.isIndexer("books")).thenReturn(true);

		var outcome = run("search", bodyWithToken(token(3)), null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadOfAnIndexNoNodeWritesStaysHere() throws IOException {
		holds(1);
		when(ownership.hasHolder("books")).thenReturn(false);
		when(ownership.indexerAddress("books")).thenReturn(Optional.of(writerAddress()));

		var outcome = run("search", bodyWithToken(token(3)), null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadWhoseWriterGaveNoAddressStaysHere() throws IOException {
		holds(1);
		when(ownership.hasHolder("books")).thenReturn(true);
		when(ownership.indexerAddress("books")).thenReturn(Optional.empty());

		var outcome = run("search", bodyWithToken(token(3)), null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	/**
	 * The endpoint reads the token again and answers with the error, so the
	 * filter must let the request through.
	 */
	@Test
	public void aReadWithATokenThatCannotBeReadStaysHere() throws IOException {
		writtenElsewhere();
		holds(1);

		var body = bodyWithToken("not a token");
		var outcome = run("search", body, null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
		assertThat(new String(outcome.entity(), StandardCharsets.UTF_8), is(body));
	}

	@Test
	public void aReadWithATokenThatCannotBeReadInTheHeaderStaysHere() throws IOException {
		writtenElsewhere();
		holds(1);

		var outcome = run("search", null, "%%%");

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadWithATokenOfAnotherIndexStaysHere() throws IOException {
		writtenElsewhere();
		holds(1);

		var other = FreshnessTokens.encode(Freshness.ofCommit(new IndexName("films", "1"), 3));
		var outcome = run("search", bodyWithToken(other), null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
	}

	@Test
	public void aReadIsServedHereWhenTheWriterCannotBeReached() throws IOException {
		int closedPort;
		try(var socket = new ServerSocket(0)) {
			closedPort = socket.getLocalPort();
		}

		holds(1);
		when(ownership.hasHolder("books")).thenReturn(true);
		when(ownership.indexerAddress("books"))
			.thenReturn(Optional.of("http://127.0.0.1:" + closedPort));

		var body = bodyWithToken(token(3));
		var outcome = run("search", body, null);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(new String(outcome.entity(), StandardCharsets.UTF_8), is(body));
		assertThat(forwards("unreachable"), is(1.0));
		assertThat(forwards(Meters.OUTCOME_SUCCESS), is(0.0));
	}

	/**
	 * A body larger than the filter reads is served here, and the endpoint
	 * still gets every byte of it.
	 */
	@Test
	public void aReadWithALargeBodyStaysHereWithItsWholeBody() throws IOException {
		writtenElsewhere();
		holds(1);

		var start = ("{\"freshness\": {\"atLeast\": \"" + token(3) + "\"}, \"padding\": \"")
			.getBytes(StandardCharsets.UTF_8);
		var end = "\"}".getBytes(StandardCharsets.UTF_8);
		var body = new byte[FreshnessForwardFilter.MAX_BUFFERED_BODY + 100];
		Arrays.fill(body, (byte) 'a');
		System.arraycopy(start, 0, body, 0, start.length);
		System.arraycopy(end, 0, body, body.length - end.length, end.length);

		var outcome = run("search", body, null, false);

		assertThat(outcome.response(), is(nullValue()));
		assertThat(received.poll(), is(nullValue()));
		assertThat(Arrays.equals(outcome.entity(), body), is(true));
	}

	@Test
	public void theTokenIsFoundAmongOtherProperties() {
		var body = "{\"query\": {\"freshness\": {\"atLeast\": \"nested\"}},"
			+ " \"limit\": 10,"
			+ " \"fields\": [\"title\", {\"atLeast\": \"in-array\"}],"
			+ " \"freshness\": {\"other\": {\"atLeast\": \"deeper\"}, \"atLeast\": \"abc\"},"
			+ " \"after\": true}";

		assertThat(FreshnessForwardFilter.tokenIn(bytes(body)), is("abc"));
	}

	@Test
	public void noTokenIsFoundInABodyWithoutOne() {
		assertThat(FreshnessForwardFilter.tokenIn(bytes("{\"query\": {}}")), is(nullValue()));
		assertThat(FreshnessForwardFilter.tokenIn(bytes("{\"freshness\": {}}")), is(nullValue()));
		assertThat(
			FreshnessForwardFilter.tokenIn(bytes("{\"freshness\": \"abc\"}")),
			is(nullValue())
		);
		assertThat(
			FreshnessForwardFilter.tokenIn(bytes("{\"freshness\": {\"atLeast\": 3}}")),
			is(nullValue())
		);
		assertThat(
			FreshnessForwardFilter.tokenIn(bytes("{\"query\": {\"freshness\": {\"atLeast\": \"x\"}}}")),
			is(nullValue())
		);
	}

	@Test
	public void noTokenIsFoundInABodyThatIsNotJson() {
		assertThat(FreshnessForwardFilter.tokenIn(null), is(nullValue()));
		assertThat(FreshnessForwardFilter.tokenIn(new byte[0]), is(nullValue()));
		assertThat(FreshnessForwardFilter.tokenIn(bytes("not json")), is(nullValue()));
		assertThat(FreshnessForwardFilter.tokenIn(bytes("[\"freshness\"]")), is(nullValue()));
		assertThat(FreshnessForwardFilter.tokenIn(bytes("{\"freshness\": {\"atLe")), is(nullValue()));
	}

	private static byte[] bytes(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}
}
