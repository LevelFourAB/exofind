package se.l4.exofind.engine.api.v1alpha1.search;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.collections.api.factory.Lists;
import org.eclipse.collections.api.list.ListIterable;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.ExternalDocumentation;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.ParameterIn;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.ExampleObject;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.security.SecurityRequirement;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import se.l4.exofind.engine.Indexes;
import se.l4.exofind.engine.api.ExofindApi;
import se.l4.exofind.engine.api.auth.RequiresPermission;
import se.l4.exofind.engine.api.errors.ErrorResponse;
import se.l4.exofind.engine.api.errors.ReturnsError;
import se.l4.exofind.engine.api.routing.ForwardsLaggingReads;
import se.l4.exofind.engine.api.routing.ServedBy;
import se.l4.exofind.engine.api.v1alpha1.FreshnessTokens;
import se.l4.exofind.engine.api.v1alpha1.search.model.ExplainResponse;
import se.l4.exofind.engine.api.v1alpha1.search.model.FacetValuesRequest;
import se.l4.exofind.engine.api.v1alpha1.search.model.FacetValuesResponse;
import se.l4.exofind.engine.api.v1alpha1.search.model.FreshnessRequest;
import se.l4.exofind.engine.api.v1alpha1.search.model.SearchRequest;
import se.l4.exofind.engine.api.v1alpha1.search.model.SearchResponse;
import se.l4.exofind.engine.api.v1alpha1.search.model.SuggestRequest;
import se.l4.exofind.engine.api.v1alpha1.search.model.SuggestResponse;
import se.l4.exofind.engine.auth.Permission;
import se.l4.exofind.engine.errors.ErrorMessage;
import se.l4.exofind.engine.errors.ErrorType;
import se.l4.exofind.engine.errors.Location;
import se.l4.exofind.engine.errors.ValidationException;
import se.l4.exofind.engine.freshness.FreshnessWaiter;
import se.l4.exofind.engine.index.Index;
import se.l4.exofind.engine.index.IndexException;
import se.l4.exofind.engine.index.IndexName;
import se.l4.exofind.engine.index.SearchDeadline;
import se.l4.exofind.engine.index.SearchTimeoutException;
import se.l4.exofind.engine.index.settings.SearchSettings;
import se.l4.exofind.engine.metrics.Meters;
import se.l4.exofind.engine.metrics.RequestMetrics;
import se.l4.exofind.engine.query.SearchExplanation;
import se.l4.exofind.engine.query.SearchResult;
import se.l4.exofind.engine.query.SuggestResult;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;

/**
 * Searching the indexes on this node.
 *
 * <p>A search runs on whichever node receives it, using the data that the node
 * has pulled. A search with a freshness token that the node is behind is sent
 * to the index writer instead, see {@code FreshnessForwardFilter}.
 *
 * <p>Offset pagination depth is capped because skipping results costs as much
 * as ranking them. Following `next`/`previous` cursors avoids depth caps
 * because those cursors carry the hit where a window ended rather than a count,
 * costing the same at any depth.
 *
 * <p>Searches with rescoring are an exception. Inside the rescore window, a
 * second pass reorders results and cursors count results instead. The cursor
 * moving past the window carries a hit position again.
 *
 * <p>The values of one facet field that start with a prefix are answered
 * beside the search, under {@code /facets/{field}/values}, counted under the
 * same query and filters a search would count them under.
 */
@Tag(
	name = "Search",
	description = "Finds documents in an index.",
	externalDocs = @ExternalDocumentation(
		description = "Search API reference",
		url = "https://exofind.dev/reference/search-api/"
	)
)
@SecurityRequirement(name = ExofindApi.API_KEY)
@Path("/v1alpha1/indexes/{name}")
@Produces(MediaType.APPLICATION_JSON)
public class SearchResource {
	private static final ErrorType IO_ERROR = ErrorType.withCode("storage:io_error")
		.withStatus(409)
		.withArguments("index")
		.withMessage("The index `{{index}}` could not be searched");

	private static final ErrorType EXPLAIN_KEY_REQUIRED =
		ErrorType.withCode("search:explain:key_required")
			.withStatus(400)
			.withMessage("An explanation is of one hit, so `key` names the document it is of");

	private static final ErrorType EXPLAIN_INDEX_INVALID =
		ErrorType.withCode("search:explain:index_out_of_range")
			.withStatus(400)
			.withArguments("index")
			.withMessage(
				"`index` counts the values of the `hits` path from zero, so `{{index}}` names none"
			);

	/**
	 * The headers of the request being served, for the freshness token a
	 * request carries in {@link FreshnessTokens#HEADER} instead of in its
	 * body. {@code null} on a resource built outside a request, the way a
	 * test builds one, which is a request with no headers.
	 */
	@Context
	HttpHeaders headers;

	private final Indexes indexes;
	private final SearchSettings searchSettings;
	private final FreshnessWaiter freshnessWaiter;
	private final RequestMetrics metrics;
	private final SearchLimits limits;
	private final Duration timeout;
	private final Duration suggestTimeout;

	@Inject
	public SearchResource(
		Indexes indexes,
		SearchSettings searchSettings,
		FreshnessWaiter freshnessWaiter,
		RequestMetrics metrics,
		@ConfigProperty(
			name = "exofind.search.max-limit",
			defaultValue = SearchLimits.DEFAULT_MAX_LIMIT
		)
		int maxLimit,
		@ConfigProperty(
			name = "exofind.search.max-page-depth",
			defaultValue = SearchLimits.DEFAULT_MAX_PAGE_DEPTH
		)
		int maxPageDepth,
		@ConfigProperty(
			name = "exofind.search.max-rescore-window",
			defaultValue = SearchLimits.DEFAULT_MAX_RESCORE_WINDOW
		)
		int maxRescoreWindow,
		@ConfigProperty(
			name = "exofind.search.max-knn-k",
			defaultValue = SearchLimits.DEFAULT_MAX_KNN_K
		)
		int maxKnnK,
		@ConfigProperty(
			name = "exofind.search.max-fuse-depth",
			defaultValue = SearchLimits.DEFAULT_MAX_FUSE_DEPTH
		)
		int maxFuseDepth,
		@ConfigProperty(
			name = "exofind.search.max-clauses",
			defaultValue = SearchLimits.DEFAULT_MAX_CLAUSES
		)
		int maxClauses,
		@ConfigProperty(
			name = "exofind.search.max-clause-depth",
			defaultValue = SearchLimits.DEFAULT_MAX_CLAUSE_DEPTH
		)
		int maxClauseDepth,
		@ConfigProperty(
			name = "exofind.search.max-facet-values",
			defaultValue = SearchLimits.DEFAULT_MAX_FACET_VALUES
		)
		int maxFacetValues,
		@ConfigProperty(
			name = "exofind.suggest.max-limit",
			defaultValue = SearchLimits.DEFAULT_MAX_SUGGESTIONS
		)
		int maxSuggestions,
		@ConfigProperty(name = "exofind.search.timeout", defaultValue = "30s")
		Duration timeout,
		@ConfigProperty(name = "exofind.suggest.timeout", defaultValue = "2s")
		Duration suggestTimeout
	) {
		this(
			indexes,
			searchSettings,
			freshnessWaiter,
			metrics,
			new SearchLimits(
				maxLimit,
				maxPageDepth,
				maxRescoreWindow,
				maxKnnK,
				maxFuseDepth,
				maxClauses,
				maxClauseDepth,
				maxFacetValues,
				maxSuggestions
			),
			timeout,
			suggestTimeout
		);
	}

	/**
	 * Create a resource with its limits given directly, the way a test does,
	 * instead of reading them from the configuration. A suggest request runs
	 * under the same budget as a search.
	 *
	 * @param limits
	 *   how much of the node one search may ask for
	 * @param timeout
	 *   how long a search may collect for. {@code null}, zero and negative
	 *   durations let a search run until it finishes
	 */
	public SearchResource(
		Indexes indexes,
		SearchSettings searchSettings,
		RequestMetrics metrics,
		SearchLimits limits,
		Duration timeout
	) {
		this(indexes, searchSettings, metrics, limits, timeout, timeout);
	}

	/**
	 * Create a resource with its limits given directly and a freshness wait of
	 * ten seconds, the way a test does.
	 */
	public SearchResource(
		Indexes indexes,
		SearchSettings searchSettings,
		RequestMetrics metrics,
		SearchLimits limits,
		Duration timeout,
		Duration suggestTimeout
	) {
		this(
			indexes,
			searchSettings,
			new FreshnessWaiter(indexes, searchSettings, Duration.ofSeconds(10)),
			metrics,
			limits,
			timeout,
			suggestTimeout
		);
	}

	/**
	 * Create a resource with its limits given directly, the way a test does,
	 * instead of reading them from the configuration.
	 *
	 * @param limits
	 *   how much of the node one search may ask for
	 * @param timeout
	 *   how long a search may collect for. {@code null}, zero and negative
	 *   durations let a search run until it finishes
	 * @param suggestTimeout
	 *   how long a suggest request may count for, bounded the same way
	 */
	public SearchResource(
		Indexes indexes,
		SearchSettings searchSettings,
		FreshnessWaiter freshnessWaiter,
		RequestMetrics metrics,
		SearchLimits limits,
		Duration timeout,
		Duration suggestTimeout
	) {
		this.indexes = indexes;
		this.searchSettings = searchSettings;
		this.freshnessWaiter = freshnessWaiter;
		this.metrics = metrics;
		this.limits = limits;
		this.timeout = timeout;
		this.suggestTimeout = suggestTimeout;
	}

	/**
	 * Search an index.
	 *
	 * @param body
	 *   what to search for; all properties are optional, and omitting the body
	 *   matches all documents
	 */
	@POST
	@Path("/search")
	@Consumes(MediaType.APPLICATION_JSON)
	@RequiresPermission(Permission.SEARCH)
	@ServedBy(ServedBy.Node.ANY_NODE)
	@Operation(
		operationId = "search",
		summary = "Search an index",
		description = """
			Executes a search query against an index on the node that \
			receives the request. A node that does not index the target \
			answers from the generation it last pulled, so a recently \
			indexed document may not appear yet."""
	)
	@APIResponse(
		responseCode = "200",
		description = "The matching documents, in the order that `sort` asks for.",
		content = @Content(
			schema = @Schema(implementation = SearchResponse.class),
			examples = @ExampleObject(
				name = "results",
				summary = "The answer to the example request",
				value = SearchResponse.EXAMPLE
			)
		)
	)
	@APIResponse(
		responseCode = "400",
		description = """
			The request is not a valid search, or it asks for more than the node \
			allows. See \
			[Search configuration](https://exofind.dev/reference/configuration/#search) \
			for the caps.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "404",
		description = """
			The index does not exist, or the key has no permissions on it. An \
			index on which a key has no permissions returns this status as \
			though it did not exist.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "409",
		description = "The index cannot be searched right now.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "503",
		description = "The search did not finish on the node.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@ReturnsError(
		value = "request:value_required",
		status = 400,
		when = "A part of the request that needs a value carries none. The `path` names it."
	)
	@ReturnsError(
		value = "search:clause:field_required",
		status = 400,
		when = "A `field` clause does not name the field to match."
	)
	@ReturnsError(
		value = "search:clause:match_required",
		status = 400,
		when = "A `field` clause does not say what to look for in the field."
	)
	@ReturnsError(
		value = "search:clause:text_required",
		status = 400,
		when = "A `text` clause carries no text to search for."
	)
	@ReturnsError(
		value = "search:clause:path_required",
		status = 400,
		when = "A `nested` clause does not name the object field to match inside."
	)
	@ReturnsError(
		value = "search:clause:vector_required",
		status = 400,
		when = "A `knn` clause carries no vector to find the neighbours of."
	)
	@ReturnsError(
		value = "search:clause:k_out_of_range",
		status = 400,
		when = "The `k` of a `knn` clause is missing, below one, or above `EXOFIND_SEARCH_MAX_KNN_K`."
	)
	@ReturnsError(
		value = "search:clause:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `boost` clause is missing, below zero or not a finite number."
	)
	@ReturnsError(
		value = "search:clause:slop_out_of_range",
		status = 400,
		when = "The `slop` of a `text` clause is below zero."
	)
	@ReturnsError(
		value = "search:clause:slop_unsupported",
		status = 400,
		when = "A `text` clause sets `slop` without matching as a phrase. Set `match` to `phrase`, or to `user`."
	)
	@ReturnsError(
		value = "search:clause:join_unsupported",
		status = 400,
		when = "A `text` clause sets `join` without matching what somebody typed. Set `match` to `user`, or say `all` or `any` in `match` itself."
	)
	@ReturnsError(
		value = "search:clause:rankings_too_few",
		status = 400,
		when = "A `fuse` clause holds fewer than two rankings to fuse."
	)
	@ReturnsError(
		value = "search:clause:ranking_empty",
		status = 400,
		when = "A ranking of a `fuse` clause holds nothing to rank by."
	)
	@ReturnsError(
		value = "search:clause:rank_constant_out_of_range",
		status = 400,
		when = "The `rankConstant` of a `fuse` clause is not a number above zero."
	)
	@ReturnsError(
		value = "search:clause:depth_out_of_range",
		status = 400,
		when = "The `depth` of a `fuse` clause is below one result, or above `EXOFIND_SEARCH_MAX_FUSE_DEPTH`."
	)
	@ReturnsError(
		value = "search:clause:interpret_fields_required",
		status = 400,
		when = "The `interpret` of a `text` clause names no target field. Name at least one, or use `auto` or `off`."
	)
	@ReturnsError(
		value = "search:clause:interpret_when_unsupported",
		status = 400,
		when = "The `when` of an `interpret` target holds a `nested`, `knn` or `fuse` clause."
	)
	@ReturnsError(
		value = "search:matcher:value_required",
		status = 400,
		when = "A matcher carries no value to look for."
	)
	@ReturnsError(
		value = "search:matcher:range_empty",
		status = 400,
		when = "A range matcher carries no bound."
	)
	@ReturnsError(
		value = "search:matcher:range_conflicting",
		status = 400,
		when = "A range matcher combines `gte` with `gt`, or `lte` with `lt`."
	)
	@ReturnsError(
		value = "search:matcher:origin_required",
		status = 400,
		when = "A distance matcher carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:matcher:radius_required",
		status = 400,
		when = "A distance matcher does not say how far from the origin values may be."
	)
	@ReturnsError(
		value = "search:filter:clause_unsupported",
		status = 400,
		when = "A clause under `filters` is neither a `field` nor a `nested` clause. A clause that scopes the whole search belongs in `query`."
	)
	@ReturnsError(
		value = "search:sort:field_required",
		status = 400,
		when = "A `sort` entry does not name the field to sort by."
	)
	@ReturnsError(
		value = "search:sort:origin_required",
		status = 400,
		when = "A `sort` entry that orders by distance carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:limit_out_of_range",
		status = 400,
		when = "`limit` is below zero or above `EXOFIND_SEARCH_MAX_LIMIT`."
	)
	@ReturnsError(
		value = "search:offset_out_of_range",
		status = 400,
		when = "`offset` is below zero."
	)
	@ReturnsError(
		value = "search:paging_conflicting",
		status = 400,
		when = "The request combines more than one of `offset`, `after` and `before`."
	)
	@ReturnsError(
		value = "search:cursor:invalid",
		status = 400,
		when = "`after` or `before` carries a cursor this engine did not hand out."
	)
	@ReturnsError(
		value = "search:cursor:sort_mismatch",
		status = 400,
		when = "A cursor is used under a different `sort` than the one it was handed out under. Start the search again from the first page."
	)
	@ReturnsError(
		value = "search:cursor:stale",
		status = 400,
		when = "A cursor was taken under this `sort` but does not name a position in it, which a `sort` field that changed type in the index definition leaves behind. Start the search again from the first page."
	)
	@ReturnsError(
		value = "search:pages:without_limit",
		status = 400,
		when = "`pages` is asked for without a `limit` above zero."
	)
	@ReturnsError(
		value = "search:pages:without_offset",
		status = 400,
		when = "`pages` is asked for from a `next` or `previous` cursor, which carries no page number. Start from `offset` or from a page's own cursor."
	)
	@ReturnsError(
		value = "search:pages:max_out_of_range",
		status = 400,
		when = "The `max` of `pages` is not above zero."
	)
	@ReturnsError(
		value = "search:facet:field_required",
		status = 400,
		when = "A facet does not name the field to count."
	)
	@ReturnsError(
		value = "search:facet:name_invalid",
		status = 400,
		when = "A facet is keyed by a blank name. Leave `name` out to key the counts by the field."
	)
	@ReturnsError(
		value = "search:facet:name_duplicate",
		status = 400,
		when = "Two facets are keyed by the same name."
	)
	@ReturnsError(
		value = "search:facet:limit_out_of_range",
		status = 400,
		when = "The `limit` of a facet asks for more values than the node allows, or for none. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "search:facet:depth_out_of_range",
		status = 400,
		when = "The `depth` of a facet counts more levels of a tree than the node allows, or none. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "search:facet:path_invalid",
		status = 400,
		when = "The `path` of a facet is blank. Leave it out to count from the top of the tree."
	)
	@ReturnsError(
		value = "search:facet:range_empty",
		status = 400,
		when = "A bucket of a facet carries no bound."
	)
	@ReturnsError(
		value = "search:facet:ranges_required",
		status = 400,
		when = "A facet counts into buckets and lists none. Leave `ranges` out to count one value at a time."
	)
	@ReturnsError(
		value = "search:facet:ranges_too_many",
		status = 400,
		when = "A facet counts into more buckets than the node allows. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "search:facet:ranges_conflicting",
		status = 400,
		when = "A facet combines `ranges` with `limit` or `order`. A facet with `ranges` answers one count per bucket, in the order the buckets are given."
	)
	@ReturnsError(
		value = "search:facet:ranges_with_tree",
		status = 400,
		when = "A facet combines `ranges` with `path` or `depth`. Those count one level of a tree, and `ranges` counts buckets."
	)
	@ReturnsError(
		value = "search:facet:exclude_filters_invalid",
		status = 400,
		when = "An entry of `excludeFilters` is blank. Leave the list out for the facet's own field, or give it empty to leave nothing out."
	)
	@ReturnsError(
		value = "search:highlight:fields_required",
		status = 400,
		when = "`highlight` names no field to highlight."
	)
	@ReturnsError(
		value = "search:highlight:field_required",
		status = 400,
		when = "An entry of the fields to highlight is blank."
	)
	@ReturnsError(
		value = "search:highlight:fragments_out_of_range",
		status = 400,
		when = "The number of fragments to highlight is not above zero."
	)
	@ReturnsError(
		value = "search:highlight:length_out_of_range",
		status = 400,
		when = "The length a highlighted fragment aims for is outside 1 to 10000 characters."
	)
	@ReturnsError(
		value = "search:matched:fields_required",
		status = 400,
		when = "`matched` names no object field to answer matched values for."
	)
	@ReturnsError(
		value = "search:matched:field_required",
		status = 400,
		when = "An entry of the fields to answer matched values for is blank."
	)
	@ReturnsError(
		value = "search:matched:fields_empty",
		status = 400,
		when = "A `matched` entry asks for only some fields of the values and names none."
	)
	@ReturnsError(
		value = "search:matched:field_not_inside",
		status = 400,
		when = "A `matched` entry names a field that is not inside its object field. Name the fields of the values by their dotted paths."
	)
	@ReturnsError(
		value = "search:matched:limit_out_of_range",
		status = 400,
		when = "A `matched` entry asks for more values per field than the node allows, or for none. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "search:hits:path_required",
		status = 400,
		when = "`hits` does not name the object field whose matched values are the hits."
	)
	@ReturnsError(
		value = "search:hits:fields_empty",
		status = 400,
		when = "`hits` asks for only some fields of the values and names none."
	)
	@ReturnsError(
		value = "search:hits:field_not_inside",
		status = 400,
		when = "`hits` names a field that is not inside the object field it stands for. Name the fields of the values by their dotted paths."
	)
	@ReturnsError(
		value = "search:hits:when_clause_unsupported",
		status = 400,
		when = "A clause under `hits.when` is neither a `field` nor a `nested` clause. A clause that scopes the whole search belongs in `query`."
	)
	@ReturnsError(
		value = "search:hits:when_scoring_unsupported",
		status = 400,
		when = "A clause under `hits.when` affects the score. Clauses that score belong in `query`."
	)
	@ReturnsError(
		value = "search:hits:when_sort_unsupported",
		status = 400,
		when = "A search whose hits are chosen by `hits.when` is ordered by a field. Order it by score."
	)
	@ReturnsError(
		value = "search:hits:sort_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field is ordered by distance."
	)
	@ReturnsError(
		value = "search:hits:knn_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field holds a `knn` clause."
	)
	@ReturnsError(
		value = "search:hits:matched_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field also asks for `matched`, which would ask a hit about itself."
	)
	@ReturnsError(
		value = "search:hits:highlight_field_not_inside",
		status = 400,
		when = "A search whose hits are the values of an object field highlights a field that is not inside those values."
	)
	@ReturnsError(
		value = "search:signal:field_required",
		status = 400,
		when = "A signal does not name the field to read its value from."
	)
	@ReturnsError(
		value = "search:signal:shape_invalid",
		status = 400,
		when = "A signal is not exactly one of `saturation`, `decay` and `linear`."
	)
	@ReturnsError(
		value = "search:signal:pivot_out_of_range",
		status = 400,
		when = "The `pivot` of a saturation signal is not a number above zero."
	)
	@ReturnsError(
		value = "search:signal:half_life_out_of_range",
		status = 400,
		when = "The `halfLife` of a decay signal is not a number of seconds above zero."
	)
	@ReturnsError(
		value = "search:signal:ceiling_out_of_range",
		status = 400,
		when = "The `ceiling` of a linear signal is not a number above zero."
	)
	@ReturnsError(
		value = "search:signal:weight_out_of_range",
		status = 400,
		when = "The `weight` of a signal is below zero."
	)
	@ReturnsError(
		value = "search:signal:mode_without_signals",
		status = 400,
		when = "`signalsMode` is given without `signals`. Give the signals as well, or leave the mode out."
	)
	@ReturnsError(
		value = "search:rescore:window_required",
		status = 400,
		when = "A `rescore` block does not say how many of the best results the second pass reaches."
	)
	@ReturnsError(
		value = "search:rescore:window_out_of_range",
		status = 400,
		when = "The `window` of a `rescore` block is below one or above `EXOFIND_SEARCH_MAX_RESCORE_WINDOW`."
	)
	@ReturnsError(
		value = "search:rescore:window_too_small",
		status = 400,
		when = "`offset` plus `limit` reaches past the `window` of a `rescore` block. Widen the window, or ask for an earlier page."
	)
	@ReturnsError(
		value = "search:rescore:empty",
		status = 400,
		when = "A `rescore` block holds neither a boost nor a signal to reorder by."
	)
	@ReturnsError(
		value = "search:rescore:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `rescore` block is below zero."
	)
	@ReturnsError(
		value = "search:rescore:hits_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field also asks to `rescore`. A second pass scores documents, so it cannot reorder values."
	)
	@ReturnsError(
		value = "search:locale_unsupported",
		status = 400,
		when = "The request names a locale this engine has no rules for."
	)
	@ReturnsError(
		value = "search:source_not_kept",
		status = 400,
		when = "`fields` asks for something only the document copy can answer on an index whose `source` is `none`."
	)
	@ReturnsError(
		value = "search:interpret:unit_required",
		status = 400,
		when = "An `interpret` target names a field that is not a number field or that declares no `unit`."
	)
	@ReturnsError(
		value = "search:filter:scoring_unsupported",
		status = 400,
		when = "A clause under `filter` affects the score. Move it out of `filter`."
	)
	@ReturnsError(
		value = "search:field_unknown",
		status = 400,
		when = "A clause names a field the index does not have."
	)
	@ReturnsError(
		value = "search:usage_unsupported",
		status = 400,
		when = "A field is not defined for the usage the clause asks of it."
	)
	@ReturnsError(
		value = "search:paging_too_deep",
		status = 400,
		when = "`offset` plus `limit` reaches past `EXOFIND_SEARCH_MAX_PAGE_DEPTH`. Follow the `next` cursor instead."
	)
	@ReturnsError(
		value = "search:clauses_too_many",
		status = 400,
		when = "The query holds more clauses than the node allows."
	)
	@ReturnsError(
		value = "search:clauses_too_deep",
		status = 400,
		when = "The query nests deeper than the node allows."
	)
	@ReturnsError(
		value = "index:not_found",
		status = 404,
		when = "The node holds no such index, or the key has no permission on it."
	)
	@ReturnsError(
		value = "index:no_live_generation",
		status = 409,
		when = "The index has no live generation. Promote one and send the request again."
	)
	@ReturnsError(
		value = "index:closed",
		status = 503,
		when = "The request raced the index being closed to free local resources. Sending it again reopens the index."
	)
	@ReturnsError(
		value = "search:timeout",
		status = 503,
		when = "The search collected for longer than `EXOFIND_SEARCH_TIMEOUT`. What it collected is dropped, so narrow the search rather than sending it again."
	)
	@ReturnsError(
		value = "search:value_invalid",
		status = 400,
		when = "A matcher is given a value of the wrong kind for the type of its field."
	)
	@ReturnsError(
		value = "search:matcher:type_unsupported",
		status = 400,
		when = "A matcher is used on a field whose type cannot answer it."
	)
	@ReturnsError(
		value = "search:no_searchable_fields",
		status = 400,
		when = "A text clause names no fields and the index has none defined for matching."
	)
	@ReturnsError(
		value = "search:nested:path_not_nested",
		status = 400,
		when = "A `nested` clause names a path whose values are flattened."
	)
	@ReturnsError(
		value = "search:nested:field_not_inside",
		status = 400,
		when = "A clause inside a `nested` clause names a field outside its path."
	)
	@ReturnsError(
		value = "search:nested:field_outside",
		status = 400,
		when = "A clause outside a `nested` clause names a field inside a nested list."
	)
	@ReturnsError(
		value = "search:nested:clause_unsupported",
		status = 400,
		when = "A `nested` clause, or the `when` of a sort or facet on a field inside a nested list, holds a clause that cannot run against a single value, such as `fuse`."
	)
	@ReturnsError(
		value = "search:interpret:fallback_unit_mismatch",
		status = 400,
		when = "A `fallback` target declares another unit than the target it stands in for."
	)
	@ReturnsError(
		value = "search:facet:range_invalid",
		status = 400,
		when = "A range bucket has `to` at or below `from`."
	)
	@ReturnsError(
		value = "search:hits:facet_unsupported",
		status = 400,
		when = "A facet of a search with `hits` names a field inside another object than the `hits` path."
	)
	@ReturnsError(
		value = "search:hits:path_not_nested",
		status = 400,
		when = "The `hits` path names an object field that is not in `nested` mode."
	)
	@ReturnsError(
		value = "search:matched:field_not_nested",
		status = 400,
		when = "A `matched` field is an object field that is not in `nested` mode."
	)
	@ReturnsError(
		value = "search:sort:nested_unsupported",
		status = 400,
		when = "A sort names a field inside a nested list in a way its values cannot be ordered."
	)
	@ReturnsError(
		value = "search:sort:type_unsupported",
		status = 400,
		when = "A sort with `when` or `fallback` names a field that is not a number or timestamp field."
	)
	@ReturnsError(
		value = "search:sort:fallback_type_mismatch",
		status = 400,
		when = "A `fallback` of a sort names a field of another type than the field of the sort."
	)
	@ReturnsError(
		value = "search:facet:fallback_unsupported",
		status = 400,
		when = "A facet with `when` or `fallback` has no `ranges`."
	)
	@ReturnsError(
		value = "search:facet:fallback_type_mismatch",
		status = 400,
		when = "A `fallback` of a facet names a field of another type than the field of the facet."
	)
	@ReturnsError(
		value = "search:hits:sort_fallback_unsupported",
		status = 400,
		when = "A sort of a search whose hits are nested values carries `when` or `fallback`."
	)
	@ReturnsError(
		value = "search:clause:k_required",
		status = 400,
		when = "A `knn` clause carries no `k`."
	)
	@ReturnsError(
		value = "search:freshness:invalid",
		status = 400,
		when = "The freshness token is not one the engine issued. Pass a token back unchanged."
	)
	@ReturnsError(
		value = "search:freshness:version_unsupported",
		status = 400,
		when = "The freshness token was issued in a format version this node does not read. The `version` argument carries it; send the request to a node of the release that issued the token."
	)
	@ReturnsError(
		value = "search:freshness:index_mismatch",
		status = 400,
		when = "The freshness token is of another index than the one in the path. The `index` argument carries the index the token is of."
	)
	@ReturnsError(
		value = "search:freshness:unavailable",
		status = 503,
		when = "The node did not reach the state the freshness token asks for within `EXOFIND_SEARCH_FRESHNESS_WAIT`. Send the request again after the `Retry-After` header."
	)
	@ForwardsLaggingReads
	@Parameter(
		name = FreshnessTokens.HEADER,
		in = ParameterIn.HEADER,
		description = """
			A freshness token, for a request that carries none in its body. \
			The body's `freshness.atLeast` is read when both are given.""",
		example = "AQoIcHJvZHVjdHMSATIYBw"
	)
	public SearchResponse search(
		@Parameter(
			description = """
				Name of the index to search. To search one generation, add \
				`@` and the name of the generation, such as `books@2`.""",
			example = "books"
		)
		@PathParam("name") String name,
		@RequestBody(content = @Content(
			schema = @Schema(implementation = SearchRequest.class),
			examples = @ExampleObject(
				name = "search",
				summary = "Text and a filter, counted by category",
				value = SearchRequest.EXAMPLE
			)
		))
		SearchRequest body
	) {
		var started = System.nanoTime();

		var index = freshnessWaiter.await(
			name,
			FreshnessTokens.decode(atLeast(body == null ? null : body.freshness()), freshnessHeader(), name)
		);
		var mapped = SearchRequestMapper.toEngine(body, limits);

		/*
		 * Settings belong to the index name, so a search naming one generation
		 * runs with the same settings the bare name does.
		 */
		var settings = searchSettings.get(IndexName.parse(name).index()).orElse(null);

		SearchResult result;
		boolean timedOut;
		try(var budget = SearchDeadline.start(timeout)) {
			result = index.search(mapped.request(), settings);
			timedOut = budget.exceeded();
		} catch(IOException e) {
			metrics.recordSearch(name, System.nanoTime() - started, false);
			throw new IndexException(IO_ERROR, e, "index", name);
		} catch(RuntimeException e) {
			metrics.recordSearch(name, System.nanoTime() - started, false);
			throw e;
		}

		/*
		 * A search that ran out of time returns what it collected before it
		 * stopped, and that page reads like a complete one. Refused here
		 * instead of answered.
		 */
		if(timedOut) {
			metrics.recordSearch(name, System.nanoTime() - started, false);
			throw new SearchTimeoutException(name, timeout);
		}

		var took = System.nanoTime() - started;
		metrics.recordSearch(name, took, true);

		if(result.relaxed() != null) {
			for(var dropped : result.relaxed().dropped()) {
				metrics.recordRelaxation(dropped.reason().name());
			}
		}

		if(result.interpreted() != null) {
			for(var filter : result.interpreted().filters()) {
				metrics.recordInterpretation(switch(filter.kind()) {
					case NUMBER -> Meters.KIND_NUMBER;
					case VALUE -> Meters.KIND_VALUE;
				});
			}
		}

		/*
		 * Kept to microseconds rather than the nanoseconds measured, so that
		 * the number reads as a time and not as the last digits of how a
		 * double divides.
		 */
		var tookMs = Math.round(took / 1_000d) / 1_000d;
		return toResponse(mapped, result, generationOf(index), freshnessOf(index), tookMs);
	}

	/**
	 * Count the values of one facet field that start with a prefix, under a
	 * search.
	 *
	 * @param body
	 *   what to count under and what the values start with; all properties
	 *   are optional, and omitting the body counts every value of the field
	 *   under everything the index holds
	 */
	@POST
	@Path("/facets/{field}/values")
	@Consumes(MediaType.APPLICATION_JSON)
	@RequiresPermission(Permission.SEARCH)
	@ServedBy(ServedBy.Node.ANY_NODE)
	@Operation(
		operationId = "searchFacetValues",
		summary = "Search the values of a facet",
		description = """
			Answers the values of one facet field that start with a prefix, \
			each with how many documents hold it under the given query and \
			filters. A filter panel asks for this while a value is typed into \
			it, to reach the values a facet of a search cut off at its limit. \
			The counts are the ones a facet of the same search answers: filter \
			entries on the facet's own field are left out, and the query and \
			every other filter narrow them.

			The prefix and the values of a string field are compared folded, \
			in case and Unicode form, so `rö` finds `Röd`. A number, boolean \
			or timestamp field compares the prefix with the value as a search \
			response shows it, ignoring case. A field whose values are paths \
			through a tree refuses a prefix. See [Searching the values of a \
			facet](https://exofind.dev/reference/search-api/#searching-the-values-of-a-facet)."""
	)
	@APIResponse(
		responseCode = "200",
		description = "The values that start with the prefix, in the order that `order` asks for.",
		content = @Content(
			schema = @Schema(implementation = FacetValuesResponse.class),
			examples = @ExampleObject(
				name = "values",
				summary = "The answer to the example request",
				value = FacetValuesResponse.EXAMPLE
			)
		)
	)
	@APIResponse(
		responseCode = "400",
		description = """
			The request is not one that can be counted, or it asks for more than \
			the node allows. See \
			[Search configuration](https://exofind.dev/reference/configuration/#search) \
			for the caps.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "404",
		description = """
			The index does not exist, or the key has no permissions on it. An \
			index on which a key has no permissions returns this status as \
			though it did not exist.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "409",
		description = "The index cannot be searched right now.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "503",
		description = "The counting did not finish on the node.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@ReturnsError(
		value = "request:value_required",
		status = 400,
		when = "A part of the request that needs a value carries none. The `path` names it."
	)
	@ReturnsError(
		value = "search:clause:field_required",
		status = 400,
		when = "A `field` clause does not name the field to match."
	)
	@ReturnsError(
		value = "search:clause:match_required",
		status = 400,
		when = "A `field` clause does not say what to look for in the field."
	)
	@ReturnsError(
		value = "search:clause:text_required",
		status = 400,
		when = "A `text` clause carries no text to search for."
	)
	@ReturnsError(
		value = "search:clause:path_required",
		status = 400,
		when = "A `nested` clause does not name the object field to match inside."
	)
	@ReturnsError(
		value = "search:clause:vector_required",
		status = 400,
		when = "A `knn` clause carries no vector to find the neighbours of."
	)
	@ReturnsError(
		value = "search:clause:k_out_of_range",
		status = 400,
		when = "The `k` of a `knn` clause is missing, below one, or above `EXOFIND_SEARCH_MAX_KNN_K`."
	)
	@ReturnsError(
		value = "search:clause:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `boost` clause is missing, below zero or not a finite number."
	)
	@ReturnsError(
		value = "search:clause:slop_out_of_range",
		status = 400,
		when = "The `slop` of a `text` clause is below zero."
	)
	@ReturnsError(
		value = "search:clause:slop_unsupported",
		status = 400,
		when = "A `text` clause sets `slop` without matching as a phrase. Set `match` to `phrase`, or to `user`."
	)
	@ReturnsError(
		value = "search:clause:join_unsupported",
		status = 400,
		when = "A `text` clause sets `join` without matching what somebody typed. Set `match` to `user`, or say `all` or `any` in `match` itself."
	)
	@ReturnsError(
		value = "search:clause:rankings_too_few",
		status = 400,
		when = "A `fuse` clause holds fewer than two rankings to fuse."
	)
	@ReturnsError(
		value = "search:clause:ranking_empty",
		status = 400,
		when = "A ranking of a `fuse` clause holds nothing to rank by."
	)
	@ReturnsError(
		value = "search:clause:rank_constant_out_of_range",
		status = 400,
		when = "The `rankConstant` of a `fuse` clause is not a number above zero."
	)
	@ReturnsError(
		value = "search:clause:depth_out_of_range",
		status = 400,
		when = "The `depth` of a `fuse` clause is below one result, or above `EXOFIND_SEARCH_MAX_FUSE_DEPTH`."
	)
	@ReturnsError(
		value = "search:clause:interpret_fields_required",
		status = 400,
		when = "The `interpret` of a `text` clause names no target field. Name at least one, or use `auto` or `off`."
	)
	@ReturnsError(
		value = "search:clause:interpret_when_unsupported",
		status = 400,
		when = "The `when` of an `interpret` target holds a `nested`, `knn` or `fuse` clause."
	)
	@ReturnsError(
		value = "search:matcher:value_required",
		status = 400,
		when = "A matcher carries no value to look for."
	)
	@ReturnsError(
		value = "search:matcher:range_empty",
		status = 400,
		when = "A range matcher carries no bound."
	)
	@ReturnsError(
		value = "search:matcher:range_conflicting",
		status = 400,
		when = "A range matcher combines `gte` with `gt`, or `lte` with `lt`."
	)
	@ReturnsError(
		value = "search:matcher:origin_required",
		status = 400,
		when = "A distance matcher carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:matcher:radius_required",
		status = 400,
		when = "A distance matcher does not say how far from the origin values may be."
	)
	@ReturnsError(
		value = "search:filter:clause_unsupported",
		status = 400,
		when = "A clause under `filters` is neither a `field` nor a `nested` clause. A clause that scopes the whole search belongs in `query`."
	)
	@ReturnsError(
		value = "search:locale_unsupported",
		status = 400,
		when = "The request names a locale this engine has no rules for."
	)
	@ReturnsError(
		value = "search:field_unknown",
		status = 400,
		when = "The request names a field the index does not have."
	)
	@ReturnsError(
		value = "search:usage_unsupported",
		status = 400,
		when = "The field is not defined for `facet` usage."
	)
	@ReturnsError(
		value = "search:facet:prefix_unsupported",
		status = 400,
		when = "A prefix was given for a field whose values are paths through a tree."
	)
	@ReturnsError(
		value = "search:facet:limit_out_of_range",
		status = 400,
		when = "`limit` is below 1 or above `EXOFIND_SEARCH_MAX_FACET_VALUES`. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "search:filter:scoring_unsupported",
		status = 400,
		when = "A clause under `filter` affects the score. Move it out of `filter`."
	)
	@ReturnsError(
		value = "search:clauses_too_many",
		status = 400,
		when = "The query holds more clauses than the node allows."
	)
	@ReturnsError(
		value = "search:clauses_too_deep",
		status = 400,
		when = "The query nests deeper than the node allows."
	)
	@ReturnsError(
		value = "index:not_found",
		status = 404,
		when = "The node holds no such index, or the key has no permission on it."
	)
	@ReturnsError(
		value = "index:no_live_generation",
		status = 409,
		when = "The index has no live generation. Promote one and send the request again."
	)
	@ReturnsError(
		value = "index:closed",
		status = 503,
		when = "The request raced the index being closed to free local resources. Sending it again reopens the index."
	)
	@ReturnsError(
		value = "search:timeout",
		status = 503,
		when = "Counting ran for longer than `EXOFIND_SEARCH_TIMEOUT`. What it collected is dropped, so narrow the search rather than sending it again."
	)
	@ReturnsError(
		value = "search:value_invalid",
		status = 400,
		when = "A matcher is given a value of the wrong kind for the type of its field."
	)
	@ReturnsError(
		value = "search:matcher:type_unsupported",
		status = 400,
		when = "A matcher is used on a field whose type cannot answer it."
	)
	@ReturnsError(
		value = "search:no_searchable_fields",
		status = 400,
		when = "A text clause names no fields and the index has none defined for matching."
	)
	@ReturnsError(
		value = "search:nested:path_not_nested",
		status = 400,
		when = "A `nested` clause names a path whose values are flattened."
	)
	@ReturnsError(
		value = "search:nested:field_not_inside",
		status = 400,
		when = "A clause inside a `nested` clause names a field outside its path."
	)
	@ReturnsError(
		value = "search:nested:field_outside",
		status = 400,
		when = "A clause outside a `nested` clause names a field inside a nested list."
	)
	@ReturnsError(
		value = "search:nested:clause_unsupported",
		status = 400,
		when = "A `nested` clause holds a clause that cannot run against a single value, such as `fuse`."
	)
	@ReturnsError(
		value = "search:interpret:unit_required",
		status = 400,
		when = "An `interpret` target names a field that is not a number field or declares no `unit`."
	)
	@ReturnsError(
		value = "search:interpret:fallback_unit_mismatch",
		status = 400,
		when = "A `fallback` target declares another unit than the target it stands in for."
	)
	@ReturnsError(
		value = "search:clause:k_required",
		status = 400,
		when = "A `knn` clause carries no `k`."
	)
	@ReturnsError(
		value = "search:freshness:invalid",
		status = 400,
		when = "The freshness token is not one the engine issued. Pass a token back unchanged."
	)
	@ReturnsError(
		value = "search:freshness:version_unsupported",
		status = 400,
		when = "The freshness token was issued in a format version this node does not read. The `version` argument carries it; send the request to a node of the release that issued the token."
	)
	@ReturnsError(
		value = "search:freshness:index_mismatch",
		status = 400,
		when = "The freshness token is of another index than the one in the path. The `index` argument carries the index the token is of."
	)
	@ReturnsError(
		value = "search:freshness:unavailable",
		status = 503,
		when = "The node did not reach the state the freshness token asks for within `EXOFIND_SEARCH_FRESHNESS_WAIT`. Send the request again after the `Retry-After` header."
	)
	@ForwardsLaggingReads
	@Parameter(
		name = FreshnessTokens.HEADER,
		in = ParameterIn.HEADER,
		description = """
			A freshness token, for a request that carries none in its body. \
			The body's `freshness.atLeast` is read when both are given.""",
		example = "AQoIcHJvZHVjdHMSATIYBw"
	)
	public FacetValuesResponse facetValues(
		@Parameter(
			description = """
				Name of the index. To count one generation, add `@` and the \
				name of the generation, such as `books@2`.""",
			example = "books"
		)
		@PathParam("name") String name,
		@Parameter(
			description = """
				The field whose values to answer, as declared in the index \
				definition. The field must have `facet` enabled.""",
			example = "brand"
		)
		@PathParam("field") String field,
		@RequestBody(content = @Content(
			schema = @Schema(implementation = FacetValuesRequest.class),
			examples = @ExampleObject(
				name = "values",
				summary = "Brands starting with `adi` among running shoes",
				value = FacetValuesRequest.EXAMPLE
			)
		))
		FacetValuesRequest body
	) {
		var started = System.nanoTime();

		var index = freshnessWaiter.await(
			name,
			FreshnessTokens.decode(atLeast(body == null ? null : body.freshness()), freshnessHeader(), name)
		);
		var request = FacetValuesRequestMapper.toEngine(field, body, limits);

		// Settings belong to the index name, see search
		var settings = searchSettings.get(IndexName.parse(name).index()).orElse(null);

		SearchResult result;
		boolean timedOut;
		try(var budget = SearchDeadline.start(timeout)) {
			result = index.search(request, settings);
			timedOut = budget.exceeded();
		} catch(IOException e) {
			metrics.recordFacetValues(name, System.nanoTime() - started, false);
			throw new IndexException(IO_ERROR, e, "index", name);
		} catch(RuntimeException e) {
			metrics.recordFacetValues(name, System.nanoTime() - started, false);
			throw e;
		}

		// Counts collected over a spent budget describe part of the index, see search
		if(timedOut) {
			metrics.recordFacetValues(name, System.nanoTime() - started, false);
			throw new SearchTimeoutException(name, timeout);
		}

		var took = System.nanoTime() - started;
		metrics.recordFacetValues(name, took, true);

		var counts = result.facets().get(field);

		return new FacetValuesResponse(
			toFacetValuesJson(counts.values()),
			counts.totalValues(),
			generationOf(index),
			freshnessOf(index),
			Math.round(took / 1_000d) / 1_000d
		);
	}

	/**
	 * Suggest what to search for, from the text typed so far.
	 *
	 * @param body
	 *   what has been typed and what to count under; all properties are
	 *   optional, and omitting the body answers the most common values
	 */
	@POST
	@Path("/suggest")
	@Consumes(MediaType.APPLICATION_JSON)
	@RequiresPermission(Permission.SEARCH)
	@ServedBy(ServedBy.Node.ANY_NODE)
	@Operation(
		operationId = "suggest",
		summary = "Suggest what to search for",
		description = """
			Answers what to search for, from the text typed into a search box \
			so far. A search box asks for this on every keystroke, and shows \
			the answer as a list to pick from.

			The suggestions are the values of the fields the search settings \
			of the index opt in with `suggest` (see [Field \
			settings](https://exofind.dev/reference/admin-api/#field-settings)), \
			that start with the text, each with how many documents hold it \
			under the given filters. An index whose settings suggest no field \
			answers an empty list. Each suggestion says how many characters \
			of it were typed, so a search box can mark the part that \
			completes the text.

			Matching rules:

			- **Folding**: The text and the values of a field are compared \
			folded in case and Unicode form, by the `normalize` step of the \
			field's `autocomplete` analyzer chain, or of the chain the engine \
			builds for `autocomplete` when the field declares none. `rö` \
			finds `Röd`. Words are not stemmed, so `shoes` does not find \
			`Shoe`.
			- **Declared labels**: The text is also compared with the label \
			the search settings declare for a value in the locale of the \
			request, so `rö` suggests the value `red` labelled `Röd` in \
			Swedish. A declared value no document holds is never suggested.
			- **Whole-value prefix**: The comparison is against the start of \
			the whole value, not of each word: `air` does not find \
			`Nike Air Max`.
			- **Ordering**: The most common values first; ties by field name, \
			then by value.
			- **Typo tolerance**: When fewer values than `limit` start with \
			a text of at least five characters and `typos` is `auto`, values \
			one mistake away from the text - a character inserted, dropped, \
			replaced, or two adjacent ones swapped - are suggested after \
			them, marked `corrected`, with `typed` at `0`. The first \
			character of the text is never read as a mistake.
			- **Counts**: The counts are the ones a facet of a search under \
			the same filters answers. A filter on a suggested field is left \
			out of that field's own counts, so a brand already ticked keeps \
			the other brands suggestable.

			A filter panel that completes the values of one facet uses \
			`POST /v1alpha1/indexes/{name}/facets/{field}/values` instead. \
			See [Suggesting what to search \
			for](https://exofind.dev/reference/search-api/#suggesting-what-to-search-for)."""
	)
	@APIResponse(
		responseCode = "200",
		description = "The suggestions, the most common first.",
		content = @Content(
			schema = @Schema(implementation = SuggestResponse.class),
			examples = @ExampleObject(
				name = "suggestions",
				summary = "The answer to the example request",
				value = SuggestResponse.EXAMPLE
			)
		)
	)
	@APIResponse(
		responseCode = "400",
		description = """
			The request is not one that can be answered, or it asks for more \
			than the node allows. See \
			[Search configuration](https://exofind.dev/reference/configuration/#search) \
			for the caps.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@ReturnsError(
		value = "search:suggest:limit_out_of_range",
		status = 400,
		when = "`limit` is below 1 or above `EXOFIND_SUGGEST_MAX_LIMIT`. The `max` argument carries the cap."
	)
	@ReturnsError(
		value = "request:value_required",
		status = 400,
		when = "A part of the request that needs a value carries none. The `path` names it."
	)
	@ReturnsError(
		value = "search:clause:field_required",
		status = 400,
		when = "A `field` clause does not name the field to match."
	)
	@ReturnsError(
		value = "search:clause:match_required",
		status = 400,
		when = "A `field` clause does not say what to look for in the field."
	)
	@ReturnsError(
		value = "search:clause:text_required",
		status = 400,
		when = "A `text` clause carries no text to search for."
	)
	@ReturnsError(
		value = "search:clause:path_required",
		status = 400,
		when = "A `nested` clause does not name the object field to match inside."
	)
	@ReturnsError(
		value = "search:clause:vector_required",
		status = 400,
		when = "A `knn` clause carries no vector to find the neighbours of."
	)
	@ReturnsError(
		value = "search:clause:k_out_of_range",
		status = 400,
		when = "The `k` of a `knn` clause is missing, below one, or above `EXOFIND_SEARCH_MAX_KNN_K`."
	)
	@ReturnsError(
		value = "search:clause:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `boost` clause is missing, below zero or not a finite number."
	)
	@ReturnsError(
		value = "search:clause:slop_out_of_range",
		status = 400,
		when = "The `slop` of a `text` clause is below zero."
	)
	@ReturnsError(
		value = "search:clause:slop_unsupported",
		status = 400,
		when = "A `text` clause sets `slop` without matching as a phrase. Set `match` to `phrase`, or to `user`."
	)
	@ReturnsError(
		value = "search:clause:join_unsupported",
		status = 400,
		when = "A `text` clause sets `join` without matching what somebody typed. Set `match` to `user`, or say `all` or `any` in `match` itself."
	)
	@ReturnsError(
		value = "search:clause:rankings_too_few",
		status = 400,
		when = "A `fuse` clause holds fewer than two rankings to fuse."
	)
	@ReturnsError(
		value = "search:clause:ranking_empty",
		status = 400,
		when = "A ranking of a `fuse` clause holds nothing to rank by."
	)
	@ReturnsError(
		value = "search:clause:rank_constant_out_of_range",
		status = 400,
		when = "The `rankConstant` of a `fuse` clause is not a number above zero."
	)
	@ReturnsError(
		value = "search:clause:depth_out_of_range",
		status = 400,
		when = "The `depth` of a `fuse` clause is below one result, or above `EXOFIND_SEARCH_MAX_FUSE_DEPTH`."
	)
	@ReturnsError(
		value = "search:clause:interpret_fields_required",
		status = 400,
		when = "The `interpret` of a `text` clause names no target field. Name at least one, or use `auto` or `off`."
	)
	@ReturnsError(
		value = "search:clause:interpret_when_unsupported",
		status = 400,
		when = "The `when` of an `interpret` target holds a `nested`, `knn` or `fuse` clause."
	)
	@ReturnsError(
		value = "search:matcher:value_required",
		status = 400,
		when = "A matcher carries no value to look for."
	)
	@ReturnsError(
		value = "search:matcher:range_empty",
		status = 400,
		when = "A range matcher carries no bound."
	)
	@ReturnsError(
		value = "search:matcher:range_conflicting",
		status = 400,
		when = "A range matcher combines `gte` with `gt`, or `lte` with `lt`."
	)
	@ReturnsError(
		value = "search:matcher:origin_required",
		status = 400,
		when = "A distance matcher carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:matcher:radius_required",
		status = 400,
		when = "A distance matcher does not say how far from the origin values may be."
	)
	@ReturnsError(
		value = "search:filter:clause_unsupported",
		status = 400,
		when = "A clause under `filters` is neither a `field` nor a `nested` clause."
	)
	@ReturnsError(
		value = "search:locale_unsupported",
		status = 400,
		when = "The request names a locale the node has no rules for."
	)
	@ReturnsError(
		value = "search:field_unknown",
		status = 400,
		when = "A filter names a field the index does not have."
	)
	@ReturnsError(
		value = "search:filter:scoring_unsupported",
		status = 400,
		when = "A clause under `filter` affects the score. Move it out of `filter`."
	)
	@ReturnsError(
		value = "search:clauses_too_many",
		status = 400,
		when = "The filter holds more clauses than the node allows."
	)
	@ReturnsError(
		value = "search:clauses_too_deep",
		status = 400,
		when = "The filter nests deeper than the node allows."
	)
	@ReturnsError(
		value = "index:not_found",
		status = 404,
		when = "The node holds no such index, or the key has no permission on it."
	)
	@ReturnsError(
		value = "index:no_live_generation",
		status = 409,
		when = "The index has no live generation. Promote one and send the request again."
	)
	@ReturnsError(
		value = "index:closed",
		status = 503,
		when = "The request raced the index being closed to free local resources. Sending it again reopens the index."
	)
	@ReturnsError(
		value = "search:timeout",
		status = 503,
		when = "Collecting ran for longer than `EXOFIND_SUGGEST_TIMEOUT`. What it collected is dropped, so narrow the filters rather than sending the request again."
	)
	@APIResponse(
		responseCode = "404",
		description = """
			The index does not exist, or the key has no permissions on it. An \
			index on which a key has no permissions returns this status as \
			though it did not exist.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "409",
		description = """
			The index currently has no live generation \
			(`index:no_live_generation`). Promote a generation and send the \
			request again.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "503",
		description = """
			The request raced the index being closed to free local resources \
			(`index:closed`). Sending the same request again reopens it.

			Also returned when counting collected for longer than \
			`EXOFIND_SUGGEST_TIMEOUT` (`search:timeout`). The counts collected \
			before the node stopped are dropped, so narrow the filters instead \
			of repeating the request.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@ReturnsError(
		value = "search:usage_unsupported",
		status = 400,
		when = "A clause, sort or facet uses a field in a way the definition does not enable for it."
	)
	@ReturnsError(
		value = "search:value_invalid",
		status = 400,
		when = "A matcher is given a value of the wrong kind for the type of its field."
	)
	@ReturnsError(
		value = "search:matcher:type_unsupported",
		status = 400,
		when = "A matcher is used on a field whose type cannot answer it."
	)
	@ReturnsError(
		value = "search:no_searchable_fields",
		status = 400,
		when = "A text clause names no fields and the index has none defined for matching."
	)
	@ReturnsError(
		value = "search:nested:path_not_nested",
		status = 400,
		when = "A `nested` clause names a path whose values are flattened."
	)
	@ReturnsError(
		value = "search:nested:field_not_inside",
		status = 400,
		when = "A clause inside a `nested` clause names a field outside its path."
	)
	@ReturnsError(
		value = "search:nested:field_outside",
		status = 400,
		when = "A clause outside a `nested` clause names a field inside a nested list."
	)
	@ReturnsError(
		value = "search:nested:clause_unsupported",
		status = 400,
		when = "A `nested` clause holds a clause that cannot run against a single value, such as `fuse`."
	)
	@ReturnsError(
		value = "search:interpret:unit_required",
		status = 400,
		when = "An `interpret` target names a field that is not a number field or declares no `unit`."
	)
	@ReturnsError(
		value = "search:interpret:fallback_unit_mismatch",
		status = 400,
		when = "A `fallback` target declares another unit than the target it stands in for."
	)
	@ReturnsError(
		value = "search:clause:k_required",
		status = 400,
		when = "A `knn` clause carries no `k`."
	)
	@ReturnsError(
		value = "search:freshness:invalid",
		status = 400,
		when = "The freshness token is not one the engine issued. Pass a token back unchanged."
	)
	@ReturnsError(
		value = "search:freshness:version_unsupported",
		status = 400,
		when = "The freshness token was issued in a format version this node does not read. The `version` argument carries it; send the request to a node of the release that issued the token."
	)
	@ReturnsError(
		value = "search:freshness:index_mismatch",
		status = 400,
		when = "The freshness token is of another index than the one in the path. The `index` argument carries the index the token is of."
	)
	@ReturnsError(
		value = "search:freshness:unavailable",
		status = 503,
		when = "The node did not reach the state the freshness token asks for within `EXOFIND_SEARCH_FRESHNESS_WAIT`. Send the request again after the `Retry-After` header."
	)
	@ForwardsLaggingReads
	@Parameter(
		name = FreshnessTokens.HEADER,
		in = ParameterIn.HEADER,
		description = """
			A freshness token, for a request that carries none in its body. \
			The body's `freshness.atLeast` is read when both are given.""",
		example = "AQoIcHJvZHVjdHMSATIYBw"
	)
	public SuggestResponse suggest(
		@Parameter(
			description = """
				Name of the index. To suggest from one generation, add `@` \
				and the name of the generation, such as `books@2`.""",
			example = "books"
		)
		@PathParam("name") String name,
		@RequestBody(content = @Content(
			schema = @Schema(implementation = SuggestRequest.class),
			examples = @ExampleObject(
				name = "suggestions",
				summary = "What to search for among shoes, from `adi`",
				value = SuggestRequest.EXAMPLE
			)
		))
		SuggestRequest body
	) {
		var started = System.nanoTime();

		var index = freshnessWaiter.await(
			name,
			FreshnessTokens.decode(atLeast(body == null ? null : body.freshness()), freshnessHeader(), name)
		);
		var request = SuggestRequestMapper.toEngine(body, limits);

		// Settings belong to the index name, see search
		var settings = searchSettings.get(IndexName.parse(name).index()).orElse(null);

		SuggestResult result;
		boolean timedOut;
		try(var budget = SearchDeadline.start(suggestTimeout)) {
			result = index.suggest(request, settings);
			timedOut = budget.exceeded();
		} catch(IOException e) {
			metrics.recordSuggest(name, System.nanoTime() - started, false);
			throw new IndexException(IO_ERROR, e, "index", name);
		} catch(RuntimeException e) {
			metrics.recordSuggest(name, System.nanoTime() - started, false);
			throw e;
		}

		// Counts collected over a spent budget describe part of the index, see search
		if(timedOut) {
			metrics.recordSuggest(name, System.nanoTime() - started, false);
			throw new SearchTimeoutException(name, suggestTimeout);
		}

		var took = System.nanoTime() - started;
		metrics.recordSuggest(name, took, true);

		var suggestions = new ArrayList<SuggestResponse.Suggestion>(result.suggestions().size());
		for(var suggestion : result.suggestions()) {
			suggestions.add(new SuggestResponse.Suggestion(
				suggestion.text(),
				suggestion.typed(),
				suggestion.corrected() ? Boolean.TRUE : null,
				suggestion.field(),
				suggestion.value(),
				suggestion.label(),
				suggestion.count()
			));
		}

		return new SuggestResponse(
			suggestions,
			generationOf(index),
			freshnessOf(index),
			Math.round(took / 1_000d) / 1_000d
		);
	}

	/**
	 * Explain how one hit scores under a search.
	 *
	 * @param name
	 * @param key
	 *   primary key of the document
	 * @param valueIndex
	 *   which value of the request's {@code hits} path to explain
	 * @param body
	 *   the search to explain the hit under, the same body a search takes
	 */
	@POST
	@Path("/search/actions/explain")
	@Consumes(MediaType.APPLICATION_JSON)
	@RequiresPermission(Permission.SEARCH)
	@ServedBy(ServedBy.Node.ANY_NODE)
	@Operation(
		operationId = "explainSearch",
		summary = "Explain how one hit scores",
		description = """
			Reports how one hit scores under a search, as a tree of steps \
			naming the clauses of the request they were compiled from and the \
			fields of the index definition they read.

			The body is a search request; `limit`, `offset`, `after`, \
			`before`, `pages`, `total`, `sort`, `facets`, `highlight`, \
			`matched`, `fields` and `rescore` are ignored, and are not \
			checked either, so a cursor taken under another sort or an \
			offset past what the node allows still gets an answer. A hit that \
			the search does not match is reported with `matched` set to \
			`false` rather than refused."""
	)
	@APIResponse(
		responseCode = "200",
		description = "How the hit scores.",
		content = @Content(
			schema = @Schema(implementation = ExplainResponse.class),
			examples = @ExampleObject(name = "explanation", value = ExplainResponse.EXAMPLE)
		)
	)
	@APIResponse(
		responseCode = "400",
		description = """
			The request is not a valid search, or the index declares no primary \
			key so a hit cannot be named.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "404",
		description = """
			The index does not exist, the key has no permissions on it, or the \
			explanation names something the index does not hold.""",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "409",
		description = "The index cannot be searched right now.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@APIResponse(
		responseCode = "503",
		description = "The explanation did not finish on the node.",
		content = @Content(schema = @Schema(implementation = ErrorResponse.class))
	)
	@ReturnsError(
		value = "request:value_required",
		status = 400,
		when = "A part of the request that needs a value carries none. The `path` names it."
	)
	@ReturnsError(
		value = "search:clause:field_required",
		status = 400,
		when = "A `field` clause does not name the field to match."
	)
	@ReturnsError(
		value = "search:clause:match_required",
		status = 400,
		when = "A `field` clause does not say what to look for in the field."
	)
	@ReturnsError(
		value = "search:clause:text_required",
		status = 400,
		when = "A `text` clause carries no text to search for."
	)
	@ReturnsError(
		value = "search:clause:path_required",
		status = 400,
		when = "A `nested` clause does not name the object field to match inside."
	)
	@ReturnsError(
		value = "search:clause:vector_required",
		status = 400,
		when = "A `knn` clause carries no vector to find the neighbours of."
	)
	@ReturnsError(
		value = "search:clause:k_out_of_range",
		status = 400,
		when = "The `k` of a `knn` clause is missing, below one, or above `EXOFIND_SEARCH_MAX_KNN_K`."
	)
	@ReturnsError(
		value = "search:clause:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `boost` clause is missing, below zero or not a finite number."
	)
	@ReturnsError(
		value = "search:clause:slop_out_of_range",
		status = 400,
		when = "The `slop` of a `text` clause is below zero."
	)
	@ReturnsError(
		value = "search:clause:slop_unsupported",
		status = 400,
		when = "A `text` clause sets `slop` without matching as a phrase. Set `match` to `phrase`, or to `user`."
	)
	@ReturnsError(
		value = "search:clause:join_unsupported",
		status = 400,
		when = "A `text` clause sets `join` without matching what somebody typed. Set `match` to `user`, or say `all` or `any` in `match` itself."
	)
	@ReturnsError(
		value = "search:clause:rankings_too_few",
		status = 400,
		when = "A `fuse` clause holds fewer than two rankings to fuse."
	)
	@ReturnsError(
		value = "search:clause:ranking_empty",
		status = 400,
		when = "A ranking of a `fuse` clause holds nothing to rank by."
	)
	@ReturnsError(
		value = "search:clause:rank_constant_out_of_range",
		status = 400,
		when = "The `rankConstant` of a `fuse` clause is not a number above zero."
	)
	@ReturnsError(
		value = "search:clause:depth_out_of_range",
		status = 400,
		when = "The `depth` of a `fuse` clause is below one result, or above `EXOFIND_SEARCH_MAX_FUSE_DEPTH`."
	)
	@ReturnsError(
		value = "search:clause:interpret_fields_required",
		status = 400,
		when = "The `interpret` of a `text` clause names no target field. Name at least one, or use `auto` or `off`."
	)
	@ReturnsError(
		value = "search:clause:interpret_when_unsupported",
		status = 400,
		when = "The `when` of an `interpret` target holds a `nested`, `knn` or `fuse` clause."
	)
	@ReturnsError(
		value = "search:matcher:value_required",
		status = 400,
		when = "A matcher carries no value to look for."
	)
	@ReturnsError(
		value = "search:matcher:range_empty",
		status = 400,
		when = "A range matcher carries no bound."
	)
	@ReturnsError(
		value = "search:matcher:range_conflicting",
		status = 400,
		when = "A range matcher combines `gte` with `gt`, or `lte` with `lt`."
	)
	@ReturnsError(
		value = "search:matcher:origin_required",
		status = 400,
		when = "A distance matcher carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:matcher:radius_required",
		status = 400,
		when = "A distance matcher does not say how far from the origin values may be."
	)
	@ReturnsError(
		value = "search:filter:clause_unsupported",
		status = 400,
		when = "A clause under `filters` is neither a `field` nor a `nested` clause. A clause that scopes the whole search belongs in `query`."
	)
	@ReturnsError(
		value = "search:filter:scoring_unsupported",
		status = 400,
		when = "A clause under `filters` affects the score. Move it out of `filters`."
	)
	@ReturnsError(
		value = "search:sort:field_required",
		status = 400,
		when = "A `sort` entry does not name the field to sort by."
	)
	@ReturnsError(
		value = "search:sort:origin_required",
		status = 400,
		when = "A `sort` entry that orders by distance carries no `lat` and `lon` to measure from."
	)
	@ReturnsError(
		value = "search:limit_out_of_range",
		status = 400,
		when = "`limit` is below zero or above `EXOFIND_SEARCH_MAX_LIMIT`."
	)
	@ReturnsError(
		value = "search:offset_out_of_range",
		status = 400,
		when = "`offset` is below zero."
	)
	@ReturnsError(
		value = "search:paging_conflicting",
		status = 400,
		when = "The request combines more than one of `offset`, `after` and `before`."
	)
	@ReturnsError(
		value = "search:paging_too_deep",
		status = 400,
		when = "`offset` plus `limit` reaches past `EXOFIND_SEARCH_MAX_PAGE_DEPTH`."
	)
	@ReturnsError(
		value = "search:cursor:invalid",
		status = 400,
		when = "`after` or `before` carries a cursor this engine did not hand out."
	)
	@ReturnsError(
		value = "search:cursor:sort_mismatch",
		status = 400,
		when = "A cursor is used under a different `sort` than the one it was handed out under."
	)
	@ReturnsError(
		value = "search:pages:without_limit",
		status = 400,
		when = "`pages` is asked for without a `limit` above zero."
	)
	@ReturnsError(
		value = "search:pages:without_offset",
		status = 400,
		when = "`pages` is asked for from a `next` or `previous` cursor, which carries no page number."
	)
	@ReturnsError(
		value = "search:pages:max_out_of_range",
		status = 400,
		when = "The `max` of `pages` is not above zero."
	)
	@ReturnsError(
		value = "search:clauses_too_many",
		status = 400,
		when = "The query holds more clauses than the node allows."
	)
	@ReturnsError(
		value = "search:clauses_too_deep",
		status = 400,
		when = "The query nests deeper than the node allows."
	)
	@ReturnsError(
		value = "search:facet:field_required",
		status = 400,
		when = "A facet does not name the field to count."
	)
	@ReturnsError(
		value = "search:facet:name_invalid",
		status = 400,
		when = "A facet is keyed by a blank name. Leave `name` out to key the counts by the field."
	)
	@ReturnsError(
		value = "search:facet:name_duplicate",
		status = 400,
		when = "Two facets are keyed by the same name."
	)
	@ReturnsError(
		value = "search:facet:limit_out_of_range",
		status = 400,
		when = "The `limit` of a facet asks for more values than the node allows, or for none."
	)
	@ReturnsError(
		value = "search:facet:depth_out_of_range",
		status = 400,
		when = "The `depth` of a facet counts more levels of a tree than the node allows, or none."
	)
	@ReturnsError(
		value = "search:facet:path_invalid",
		status = 400,
		when = "The `path` of a facet is blank. Leave it out to count from the top of the tree."
	)
	@ReturnsError(
		value = "search:facet:range_empty",
		status = 400,
		when = "A bucket of a facet carries no bound."
	)
	@ReturnsError(
		value = "search:facet:ranges_required",
		status = 400,
		when = "A facet counts into buckets and lists none. Leave `ranges` out to count one value at a time."
	)
	@ReturnsError(
		value = "search:facet:ranges_too_many",
		status = 400,
		when = "A facet counts into more buckets than the node allows."
	)
	@ReturnsError(
		value = "search:facet:ranges_conflicting",
		status = 400,
		when = "A facet combines `ranges` with `limit` or `order`. A facet with `ranges` answers one count per bucket, in the order the buckets are given."
	)
	@ReturnsError(
		value = "search:facet:ranges_with_tree",
		status = 400,
		when = "A facet combines `ranges` with `path` or `depth`. Those count one level of a tree, and `ranges` counts buckets."
	)
	@ReturnsError(
		value = "search:facet:exclude_filters_invalid",
		status = 400,
		when = "An entry of `excludeFilters` is blank."
	)
	@ReturnsError(
		value = "search:highlight:fields_required",
		status = 400,
		when = "`highlight` names no field to highlight."
	)
	@ReturnsError(
		value = "search:highlight:field_required",
		status = 400,
		when = "An entry of the fields to highlight is blank."
	)
	@ReturnsError(
		value = "search:highlight:fragments_out_of_range",
		status = 400,
		when = "The number of fragments to highlight is not above zero."
	)
	@ReturnsError(
		value = "search:highlight:length_out_of_range",
		status = 400,
		when = "The length a highlighted fragment aims for is outside 1 to 10000 characters."
	)
	@ReturnsError(
		value = "search:matched:fields_required",
		status = 400,
		when = "`matched` names no object field to answer matched values for."
	)
	@ReturnsError(
		value = "search:matched:field_required",
		status = 400,
		when = "An entry of the fields to answer matched values for is blank."
	)
	@ReturnsError(
		value = "search:matched:fields_empty",
		status = 400,
		when = "A `matched` entry asks for only some fields of the values and names none."
	)
	@ReturnsError(
		value = "search:matched:field_not_inside",
		status = 400,
		when = "A `matched` entry names a field that is not inside its object field."
	)
	@ReturnsError(
		value = "search:matched:limit_out_of_range",
		status = 400,
		when = "A `matched` entry asks for more values per field than the node allows, or for none."
	)
	@ReturnsError(
		value = "search:hits:path_required",
		status = 400,
		when = "`hits` does not name the object field whose matched values are the hits."
	)
	@ReturnsError(
		value = "search:hits:fields_empty",
		status = 400,
		when = "`hits` asks for only some fields of the values and names none."
	)
	@ReturnsError(
		value = "search:hits:field_not_inside",
		status = 400,
		when = "`hits` names a field that is not inside the object field it stands for."
	)
	@ReturnsError(
		value = "search:hits:when_clause_unsupported",
		status = 400,
		when = "A clause under `hits.when` is neither a `field` nor a `nested` clause."
	)
	@ReturnsError(
		value = "search:hits:when_scoring_unsupported",
		status = 400,
		when = "A clause under `hits.when` affects the score. Clauses that score belong in `query`."
	)
	@ReturnsError(
		value = "search:hits:when_sort_unsupported",
		status = 400,
		when = "A search whose hits are chosen by `hits.when` is ordered by a field. Order it by score."
	)
	@ReturnsError(
		value = "search:hits:sort_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field is ordered by distance."
	)
	@ReturnsError(
		value = "search:hits:knn_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field holds a `knn` clause."
	)
	@ReturnsError(
		value = "search:hits:matched_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field also asks for `matched`."
	)
	@ReturnsError(
		value = "search:hits:highlight_field_not_inside",
		status = 400,
		when = "A search whose hits are the values of an object field highlights a field that is not inside those values."
	)
	@ReturnsError(
		value = "search:signal:field_required",
		status = 400,
		when = "A signal does not name the field to read its value from."
	)
	@ReturnsError(
		value = "search:signal:shape_invalid",
		status = 400,
		when = "A signal is not exactly one of `saturation`, `decay` and `linear`."
	)
	@ReturnsError(
		value = "search:signal:pivot_out_of_range",
		status = 400,
		when = "The `pivot` of a saturation signal is not a number above zero."
	)
	@ReturnsError(
		value = "search:signal:half_life_out_of_range",
		status = 400,
		when = "The `halfLife` of a decay signal is not a number of seconds above zero."
	)
	@ReturnsError(
		value = "search:signal:ceiling_out_of_range",
		status = 400,
		when = "The `ceiling` of a linear signal is not a number above zero."
	)
	@ReturnsError(
		value = "search:signal:weight_out_of_range",
		status = 400,
		when = "The `weight` of a signal is below zero."
	)
	@ReturnsError(
		value = "search:signal:mode_without_signals",
		status = 400,
		when = "`signalsMode` is given without `signals`."
	)
	@ReturnsError(
		value = "search:rescore:window_required",
		status = 400,
		when = "A `rescore` block does not say how many of the best results the second pass reaches."
	)
	@ReturnsError(
		value = "search:rescore:window_out_of_range",
		status = 400,
		when = "The `window` of a `rescore` block is below one or above `EXOFIND_SEARCH_MAX_RESCORE_WINDOW`."
	)
	@ReturnsError(
		value = "search:rescore:window_too_small",
		status = 400,
		when = "`offset` plus `limit` reaches past the `window` of a `rescore` block."
	)
	@ReturnsError(
		value = "search:rescore:empty",
		status = 400,
		when = "A `rescore` block holds neither a boost nor a signal to reorder by."
	)
	@ReturnsError(
		value = "search:rescore:weight_out_of_range",
		status = 400,
		when = "The `weight` of a `rescore` block is below zero."
	)
	@ReturnsError(
		value = "search:rescore:hits_unsupported",
		status = 400,
		when = "A search whose hits are the values of an object field also asks to `rescore`."
	)
	@ReturnsError(
		value = "search:locale_unsupported",
		status = 400,
		when = "The request names a locale this engine has no rules for."
	)
	@ReturnsError(
		value = "index:no_primary_key",
		status = 400,
		when = "The index declares no primary key, so a hit cannot be named."
	)
	@ReturnsError(
		value = "search:explain:key_required",
		status = 400,
		when = "The request carries no `key`, so it names no hit to explain."
	)
	@ReturnsError(
		value = "search:explain:index_out_of_range",
		status = 400,
		when = "`index` is below zero, so it names no value of the `hits` path."
	)
	@ReturnsError(
		value = "search:explain:document_not_found",
		status = 404,
		when = "Nothing is indexed under `key`."
	)
	@ReturnsError(
		value = "search:explain:value_not_found",
		status = 404,
		when = "The document holds no value along the `hits` path at `index`."
	)
	@ReturnsError(
		value = "index:not_found",
		status = 404,
		when = "The node holds no such index, or the key has no permission on it."
	)
	@ReturnsError(
		value = "index:no_live_generation",
		status = 409,
		when = "The index has no live generation. Promote one and send the request again."
	)
	@ReturnsError(
		value = "index:closed",
		status = 503,
		when = "The request raced the index being closed to free local resources. Sending it again reopens the index."
	)
	@ReturnsError(
		value = "search:timeout",
		status = 503,
		when = "The search behind the explanation ran for longer than `EXOFIND_SEARCH_TIMEOUT`."
	)
	@ReturnsError(
		value = "search:field_unknown",
		status = 400,
		when = "A clause, sort or facet names a field the index does not have."
	)
	@ReturnsError(
		value = "search:usage_unsupported",
		status = 400,
		when = "A clause, sort or facet uses a field in a way the definition does not enable for it."
	)
	@ReturnsError(
		value = "search:value_invalid",
		status = 400,
		when = "A matcher is given a value of the wrong kind for the type of its field."
	)
	@ReturnsError(
		value = "search:matcher:type_unsupported",
		status = 400,
		when = "A matcher is used on a field whose type cannot answer it."
	)
	@ReturnsError(
		value = "search:no_searchable_fields",
		status = 400,
		when = "A text clause names no fields and the index has none defined for matching."
	)
	@ReturnsError(
		value = "search:nested:path_not_nested",
		status = 400,
		when = "A `nested` clause names a path whose values are flattened."
	)
	@ReturnsError(
		value = "search:nested:field_not_inside",
		status = 400,
		when = "A clause inside a `nested` clause names a field outside its path."
	)
	@ReturnsError(
		value = "search:nested:field_outside",
		status = 400,
		when = "A clause outside a `nested` clause names a field inside a nested list."
	)
	@ReturnsError(
		value = "search:nested:clause_unsupported",
		status = 400,
		when = "A `nested` clause, or the `when` of a sort or facet on a field inside a nested list, holds a clause that cannot run against a single value, such as `fuse`."
	)
	@ReturnsError(
		value = "search:interpret:unit_required",
		status = 400,
		when = "An `interpret` target names a field that is not a number field or declares no `unit`."
	)
	@ReturnsError(
		value = "search:interpret:fallback_unit_mismatch",
		status = 400,
		when = "A `fallback` target declares another unit than the target it stands in for."
	)
	@ReturnsError(
		value = "search:source_not_kept",
		status = 400,
		when = "`fields` names something only the document copy can answer, and the index keeps none."
	)
	@ReturnsError(
		value = "search:facet:range_invalid",
		status = 400,
		when = "A range bucket has `to` at or below `from`."
	)
	@ReturnsError(
		value = "search:hits:facet_unsupported",
		status = 400,
		when = "A facet of a search with `hits` names a field inside another object than the `hits` path."
	)
	@ReturnsError(
		value = "search:hits:path_not_nested",
		status = 400,
		when = "The `hits` path names an object field that is not in `nested` mode."
	)
	@ReturnsError(
		value = "search:matched:field_not_nested",
		status = 400,
		when = "A `matched` field is an object field that is not in `nested` mode."
	)
	@ReturnsError(
		value = "search:sort:nested_unsupported",
		status = 400,
		when = "A sort names a field inside a nested list in a way its values cannot be ordered."
	)
	@ReturnsError(
		value = "search:sort:type_unsupported",
		status = 400,
		when = "A sort with `when` or `fallback` names a field that is not a number or timestamp field."
	)
	@ReturnsError(
		value = "search:sort:fallback_type_mismatch",
		status = 400,
		when = "A `fallback` of a sort names a field of another type than the field of the sort."
	)
	@ReturnsError(
		value = "search:facet:fallback_unsupported",
		status = 400,
		when = "A facet with `when` or `fallback` has no `ranges`."
	)
	@ReturnsError(
		value = "search:facet:fallback_type_mismatch",
		status = 400,
		when = "A `fallback` of a facet names a field of another type than the field of the facet."
	)
	@ReturnsError(
		value = "search:hits:sort_fallback_unsupported",
		status = 400,
		when = "A sort of a search whose hits are nested values carries `when` or `fallback`."
	)
	@ReturnsError(
		value = "search:cursor:stale",
		status = 400,
		when = "The cursor was taken under this sort, but the values it carries no longer fit how the index defines the sort. Start from the first page."
	)
	@ReturnsError(
		value = "search:clause:k_required",
		status = 400,
		when = "A `knn` clause carries no `k`."
	)
	@ReturnsError(
		value = "search:freshness:invalid",
		status = 400,
		when = "The freshness token is not one the engine issued. Pass a token back unchanged."
	)
	@ReturnsError(
		value = "search:freshness:version_unsupported",
		status = 400,
		when = "The freshness token was issued in a format version this node does not read. The `version` argument carries it; send the request to a node of the release that issued the token."
	)
	@ReturnsError(
		value = "search:freshness:index_mismatch",
		status = 400,
		when = "The freshness token is of another index than the one in the path. The `index` argument carries the index the token is of."
	)
	@ReturnsError(
		value = "search:freshness:unavailable",
		status = 503,
		when = "The node did not reach the state the freshness token asks for within `EXOFIND_SEARCH_FRESHNESS_WAIT`. Send the request again after the `Retry-After` header."
	)
	@ForwardsLaggingReads
	@Parameter(
		name = FreshnessTokens.HEADER,
		in = ParameterIn.HEADER,
		description = """
			A freshness token, for a request that carries none in its body. \
			The body's `freshness.atLeast` is read when both are given.""",
		example = "AQoIcHJvZHVjdHMSATIYBw"
	)
	public ExplainResponse explain(
		@Parameter(
			description = """
				Name of the index to search. To explain against one \
				generation, add `@` and the name of the generation, such as \
				`books@2`.""",
			example = "books"
		)
		@PathParam("name") String name,
		@Parameter(
			description = """
				Primary key of the document, read as the type of the key \
				field. For a search whose `hits` names an object field, \
				provide the key of the document holding the value, which is \
				what such a hit reports as its `id`.""",
			example = "9781234567890",
			required = true
		)
		@QueryParam("key") String key,
		@Parameter(
			description = """
				Position of the value to explain among the document's values \
				of the `hits` path, which is what such a hit reports as its \
				`index`. Read only by a search whose hits are values.""",
			example = "0"
		)
		@QueryParam("index") @DefaultValue("0") int valueIndex,
		@RequestBody(content = @Content(
			schema = @Schema(implementation = SearchRequest.class),
			examples = @ExampleObject(
				name = "search",
				summary = "The search to explain the hit against",
				value = SearchRequest.EXAMPLE
			)
		))
		SearchRequest body
	) {
		var started = System.nanoTime();

		var errors = Lists.mutable.<ErrorMessage>empty();

		if(key == null || key.isEmpty()) {
			errors.add(EXPLAIN_KEY_REQUIRED.toMessage(Location.create("key")));
		}

		if(valueIndex < 0) {
			errors.add(
				EXPLAIN_INDEX_INVALID.toMessage(Location.create("index"), "index", valueIndex)
			);
		}

		if(errors.notEmpty()) {
			throw new ValidationException(errors);
		}

		var index = freshnessWaiter.await(
			name,
			FreshnessTokens.decode(atLeast(body == null ? null : body.freshness()), freshnessHeader(), name)
		);
		var mapped = SearchRequestMapper.toExplained(body, limits);

		// Settings belong to the index name, the way they do for a search
		var settings = searchSettings.get(IndexName.parse(name).index()).orElse(null);

		SearchExplanation explanation;
		boolean timedOut;
		try(var budget = SearchDeadline.start(timeout)) {
			explanation = index.explain(
				mapped.request(),
				index.parsePrimaryKey(key),
				valueIndex,
				settings
			);
			timedOut = budget.exceeded();
		} catch(IOException e) {
			metrics.recordExplain(name, System.nanoTime() - started, false);
			throw new IndexException(IO_ERROR, e, "index", name);
		} catch(RuntimeException e) {
			metrics.recordExplain(name, System.nanoTime() - started, false);
			throw e;
		}

		if(timedOut) {
			metrics.recordExplain(name, System.nanoTime() - started, false);
			throw new SearchTimeoutException(name, timeout);
		}

		var took = System.nanoTime() - started;
		metrics.recordExplain(name, took, true);

		return new ExplainResponse(
			explanation.matched(),
			explanation.score(),
			toDetailJson(explanation.detail()),
			toRelaxedJson(explanation.relaxed()),
			toInterpretedJson(explanation.interpreted()),
			generationOf(index),
			freshnessOf(index),
			Math.round(took / 1_000d) / 1_000d
		);
	}

	/**
	 * Get the name of the generation that answered a request.
	 *
	 * <p>A request names either the index, which resolves to the generation
	 * that is live when the request arrives, or one generation of the index.
	 * The answer says which generation it was either way.
	 */
	private static String generationOf(Index index) {
		return IndexName.parse(index.getId()).generation();
	}

	/**
	 * Get the state a request was answered from, as the token the answer
	 * carries so that a later request can demand at least it.
	 */
	private String freshnessOf(Index index) {
		return FreshnessTokens.encode(freshnessWaiter.stateOf(index));
	}

	/**
	 * The token a body carries, or {@code null} when it carries none.
	 */
	private static String atLeast(FreshnessRequest freshness) {
		return freshness == null ? null : freshness.atLeast();
	}

	/**
	 * The token the request carries in its header, or {@code null} when it
	 * carries none.
	 */
	private String freshnessHeader() {
		return headers == null ? null : headers.getHeaderString(FreshnessTokens.HEADER);
	}

	private static ExplainResponse.Detail toDetailJson(SearchExplanation.Detail detail) {
		var children = new ArrayList<ExplainResponse.Detail>(detail.children().size());
		for(var child : detail.children()) {
			children.add(toDetailJson(child));
		}

		return new ExplainResponse.Detail(
			detail.matched(),
			detail.score(),
			detail.description(),
			detail.clause(),
			detail.clauseType(),
			detail.field(),
			detail.usage(),
			detail.locale(),
			children
		);
	}

	private SearchResponse toResponse(
		SearchRequestMapper.Mapped mapped,
		SearchResult result,
		String generation,
		String freshness,
		double tookMs
	) {
		/*
		 * A search made only of filters computes no scores, and a score is
		 * then left out of every hit rather than defaulted to something that
		 * looks like a value. Whether one was computed is the engine's to say:
		 * a ranking signal and a second pass each order results by a score
		 * that no clause of the request asked for.
		 */
		var scores = result.scored();
		var highlighting = mapped.request().highlight().notEmpty();
		var matching = mapped.request().matched().notEmpty();

		var hits = new ArrayList<SearchResponse.Hit>(result.hits().size());
		for(var hit : result.hits()) {
			hits.add(
				new SearchResponse.Hit(
					hit.id(),
					hit.index(),
					hit.valueKey(),
					scores ? hit.score() : null,
					hit.value(),
					hit.document(),
					/*
					 * Present whenever highlighting was asked for, so a caller
					 * can count on the key - possibly empty, when nothing in
					 * the hit matched the text of the search.
					 */
					highlighting ? toHighlightsJson(hit) : null,
					matching ? toMatchedJson(hit) : null
				)
			);
		}

		return new SearchResponse(
			hits,
			new SearchResponse.Total(result.total().count(), result.total().exact()),
			result.documents() == null
				? null
				: new SearchResponse.Total(
					result.documents().count(),
					result.documents().exact()
				),
			toFacetsJson(mapped.request(), result),
			toPage(mapped, result),
			toRelaxedJson(result.relaxed()),
			toInterpretedJson(result.interpreted()),
			generation,
			freshness,
			tookMs
		);
	}

	/**
	 * Shape what the search read out of its text, or {@code null} when it
	 * read nothing - the key is only there when the results answer a filter
	 * nobody wrote.
	 */
	private static SearchResponse.Interpreted toInterpretedJson(
		SearchResult.Interpreted interpreted
	) {
		if(interpreted == null) {
			return null;
		}

		var filters = new ArrayList<SearchResponse.Interpreted.Filter>(
			interpreted.filters().size()
		);

		for(var filter : interpreted.filters()) {
			var when = filter.when().isEmpty()
				? null
				: filter.when().collect(SearchRequestMapper::toClauseJson).toList();
			var fallback = filter.fallback().isEmpty()
				? null
				: SearchRequestMapper.toTargetsJson(filter.fallback());

			filters.add(
				new SearchResponse.Interpreted.Filter(
					filter.field(),
					when,
					SearchRequestMapper.toMatcherJson(filter.matcher()),
					filter.words().toList(),
					fallback
				)
			);
		}

		return new SearchResponse.Interpreted(filters, interpreted.text());
	}

	/**
	 * Shape what the search let go of, or {@code null} when it let go of
	 * nothing - the key is only there when the results answer less than what
	 * was asked for.
	 */
	private static SearchResponse.Relaxed toRelaxedJson(SearchResult.Relaxed relaxed) {
		if(relaxed == null) {
			return null;
		}

		var dropped = new ArrayList<SearchResponse.Relaxed.Dropped>(
			relaxed.dropped().size()
		);

		for(var word : relaxed.dropped()) {
			dropped.add(
				new SearchResponse.Relaxed.Dropped(
					word.word(),
					switch(word.reason()) {
						case UNMATCHED -> SearchResponse.Relaxed.Dropped.Reason.UNMATCHED;
						case COMMON -> SearchResponse.Relaxed.Dropped.Reason.COMMON;
					}
				)
			);
		}

		return new SearchResponse.Relaxed(dropped, relaxed.text());
	}

	/**
	 * Shape the facet counts, keyed by name in the order the request asked
	 * for them - or {@code null} when the request asked for none, so the key
	 * is only present when it was asked about.
	 */
	private static Map<String, SearchResponse.Facet> toFacetsJson(
		se.l4.exofind.engine.query.SearchRequest request,
		SearchResult result
	) {
		if(request.facets().isEmpty()) {
			return null;
		}

		var facets = new LinkedHashMap<String, SearchResponse.Facet>();
		for(var facet : request.facets()) {
			var counts = result.facets().get(facet.name());

			if(facet.ranges().isEmpty()) {
				facets.put(
					facet.name(),
					new SearchResponse.Facet(
						toFacetValuesJson(counts.values()),
						counts.totalValues(),
						null
					)
				);
			} else {
				var buckets = new ArrayList<SearchResponse.FacetBucket>(counts.buckets().size());
				for(var bucket : counts.buckets()) {
					buckets.add(
						new SearchResponse.FacetBucket(bucket.from(), bucket.to(), bucket.count())
					);
				}

				facets.put(facet.name(), new SearchResponse.Facet(null, null, buckets));
			}
		}

		return facets;
	}

	/**
	 * Shape the counts per value, keeping the levels of a tree nested the way
	 * the counting answered them. A value that is not part of a tree carries
	 * neither a path nor levels below it, and leaves both out of the response.
	 */
	private static List<SearchResponse.FacetValue> toFacetValuesJson(
		ListIterable<SearchResult.Facet.Value> values
	) {
		var result = new ArrayList<SearchResponse.FacetValue>(values.size());
		for(var value : values) {
			result.add(new SearchResponse.FacetValue(
				value.value(),
				value.count(),
				value.label(),
				value.path(),
				value.path() == null ? null : toFacetValuesJson(value.children()),
				value.path() == null ? null : value.totalChildren()
			));
		}

		return result;
	}

	private static Map<String, List<String>> toHighlightsJson(SearchResult.Hit hit) {
		var result = new LinkedHashMap<String, List<String>>();
		hit.highlights().forEachKeyValue(
			(field, fragments) -> result.put(field, fragments.castToList())
		);

		return result;
	}

	private static Map<String, SearchResponse.MatchedValues> toMatchedJson(SearchResult.Hit hit) {
		var result = new LinkedHashMap<String, SearchResponse.MatchedValues>();
		hit.matched().forEachKeyValue(
			(field, matched) -> result.put(
				field,
				new SearchResponse.MatchedValues(
					matched.values() == null ? null : matched.values().castToList(),
					matched.totalValues()
				)
			)
		);

		return result;
	}

	private SearchResponse.Page toPage(
		SearchRequestMapper.Mapped mapped,
		SearchResult result
	) {
		var request = mapped.request();
		var limit = request.limit();
		var fingerprint = mapped.fingerprint();

		/*
		 * A window reached through a keyset cursor sits after or before a
		 * hit rather than at a count, so there is no offset to report - and
		 * no numbered pages to build from one.
		 */
		var keyset = request.after() != null || request.before() != null;
		var offset = keyset ? null : (Integer) request.offset();

		/*
		 * `next` and `previous` continue past the hits of this window, so
		 * they are keyset cursors - which is what lets them keep going where
		 * offsets are capped. Whether there is anything to continue to is
		 * known exactly when the offset is; a window continued from a keyset
		 * cursor only knows a full window may have more, and a cursor that
		 * turns out to point past the end answers an empty window rather
		 * than being wrong to hand out. Walking back to the first page is
		 * the everyday way to meet one: a full window at the start of the
		 * results reads the same here as a full window in the middle, and
		 * counting what lies outside it is the work keyset paging exists to
		 * avoid. The response schema says so, so a client can expect it.
		 */
		/*
		 * A second pass reorders the window it covers, and no key names a
		 * position in that order - so inside it the two cursors count results
		 * instead. The one continuing past the window is a key again: it is the
		 * position the first pass left off at, which is where the results below
		 * the window carry on from.
		 */
		var rescore = request.rescore();

		String previous = null;
		String next = null;

		if(limit > 0) {
			var hits = result.hits();

			if(hits.notEmpty()) {
				var first = new SearchCursor.Keyset(fingerprint, hits.getFirst().key()).encode();
				var last = new SearchCursor.Keyset(fingerprint, hits.getLast().key()).encode();
				var full = hits.size() == limit;

				if(request.after() != null) {
					previous = first;
					next = full ? last : null;
				} else if(request.before() != null) {
					previous = full ? first : null;
					next = last;
				} else if(rescore != null) {
					if(request.offset() > 0) {
						previous = new SearchCursor.Offset(
							fingerprint,
							Math.max(0, request.offset() - limit)
						).encode();
					}

					/*
					 * Nothing follows a page that ends where the results do,
					 * inside the window or past it - the same thing the plain
					 * branch below asks before it hands out a `next`.
					 */
					var nextOffset = (long) request.offset() + limit;
					if(nextOffset < result.total().count()) {
						if(nextOffset >= rescore.window()) {
							next = result.windowEnd() == null
								? null
								: new SearchCursor.Keyset(fingerprint, result.windowEnd()).encode();
						} else {
							next = new SearchCursor.Offset(fingerprint, (int) nextOffset).encode();
						}
					}
				} else {
					if(request.offset() > 0) {
						previous = first;
					}

					var nextOffset = (long) request.offset() + limit;
					if(nextOffset < result.total().count()) {
						next = last;
					}
				}
			} else if(!keyset && request.offset() > 0) {
				// A window past the end has no hit to key on, but still points back
				previous = new SearchCursor.Offset(
					fingerprint,
					Math.max(0, request.offset() - limit)
				).encode();
			}
		}

		/*
		 * Numbered pages stop where the second pass does. A page past the
		 * window is refused rather than answered in another order, so offering
		 * its number would offer an error.
		 */
		var numbered = rescore == null
			? result.total().count()
			: Math.min(result.total().count(), rescore.window());

		var pages = mapped.pagesMax() != null
			? toPages(fingerprint, limit, request.offset(), numbered, mapped.pagesMax())
			: null;

		return new SearchResponse.Page(limit, offset, previous, next, pages);
	}

	/**
	 * Number the pages, windowed so a pager renders {@code 1 2 3 … 7} - up to
	 * {@code max} entries split over the start of the list, the pages around
	 * the current one and the end.
	 */
	private SearchResponse.Pages toPages(
		int fingerprint,
		int limit,
		int offset,
		long totalCount,
		int max
	) {
		var count = (totalCount + limit - 1) / limit;
		var current = offset / limit + 1;

		/*
		 * The deepest page whose window still fits under the paging cap.
		 * Pages past it would be refused if asked for, so they are never
		 * offered - which is why the end of the list can be missing.
		 */
		var lastReachable = limits.maxPageDepth() / limit;

		if(count == 0) {
			return new SearchResponse.Pages(0, null, null, List.of(), List.of(), List.of());
		}

		long startLo = 1, startHi;
		long midLo = 0, midHi = -1;
		long endLo = 0, endHi = -1;

		if(count <= max) {
			startHi = count;
		} else {
			var window = max - 2;
			var lo = current - (window / 2);
			var hi = lo + window - 1;

			if(lo <= 2) {
				/*
				 * The window touches the start of the list, so the two run
				 * together instead of being separated by an ellipsis that
				 * would hide nothing.
				 */
				startHi = max - 1;
				endLo = endHi = count;
			} else if(hi >= count - 1) {
				startHi = 1;
				endLo = count - window;
				endHi = count;
			} else {
				startHi = 1;
				midLo = lo;
				midHi = hi;
				endLo = endHi = count;
			}
		}

		var previous = current > 1 && current - 1 <= count
			? pageRef(fingerprint, limit, current - 1, current)
			: null;
		var next = current < count && current + 1 <= lastReachable
			? pageRef(fingerprint, limit, current + 1, current)
			: null;

		var end = count <= lastReachable
			? pageRefs(fingerprint, limit, endLo, endHi, current, lastReachable)
			: null;

		return new SearchResponse.Pages(
			count,
			previous,
			next,
			pageRefs(fingerprint, limit, startLo, startHi, current, lastReachable),
			pageRefs(fingerprint, limit, midLo, midHi, current, lastReachable),
			end
		);
	}

	private static List<SearchResponse.PageRef> pageRefs(
		int fingerprint,
		int limit,
		long lo,
		long hi,
		long current,
		long lastReachable
	) {
		var refs = new ArrayList<SearchResponse.PageRef>();
		for(var number = lo; number <= hi && number <= lastReachable; number++) {
			refs.add(pageRef(fingerprint, limit, number, current));
		}

		return refs;
	}

	private static SearchResponse.PageRef pageRef(
		int fingerprint,
		int limit,
		long number,
		long current
	) {
		return new SearchResponse.PageRef(
			number,
			new SearchCursor.Offset(fingerprint, (int) ((number - 1) * limit)).encode(),
			number == current ? true : null
		);
	}
}
