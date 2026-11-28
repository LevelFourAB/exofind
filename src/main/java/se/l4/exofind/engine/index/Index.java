package se.l4.exofind.engine.index;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.facet.FacetsCollector;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.DocValuesType;
import org.apache.lucene.index.FieldInfos;
import org.apache.lucene.index.IndexCommit;
import org.apache.lucene.index.IndexNotFoundException;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.IndexWriterConfig.OpenMode;
import org.apache.lucene.index.KeepOnlyLastCommitDeletionPolicy;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.MultiBits;
import org.apache.lucene.index.MultiReader;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.SnapshotDeletionPolicy;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.index.TieredMergePolicy;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.CollectionTerminatedException;
import org.apache.lucene.search.Collector;
import org.apache.lucene.search.CollectorManager;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LeafCollector;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.QueryRescorer;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.search.UsageTrackingQueryCachingPolicy;
import org.apache.lucene.search.join.BitSetProducer;
import org.apache.lucene.search.join.QueryBitSetProducer;
import org.apache.lucene.search.join.ToChildBlockJoinQuery;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BitDocIdSet;
import org.apache.lucene.util.BitSetIterator;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.FixedBitSet;
import org.eclipse.collections.api.factory.Maps;
import org.eclipse.collections.api.factory.Sets;
import org.eclipse.collections.api.factory.primitive.IntLists;
import org.eclipse.collections.api.factory.primitive.IntObjectMaps;
import org.eclipse.collections.api.factory.primitive.IntSets;
import org.eclipse.collections.api.list.ImmutableList;
import org.eclipse.collections.api.list.ListIterable;
import org.eclipse.collections.api.list.MutableList;
import org.eclipse.collections.api.list.primitive.MutableIntList;
import org.eclipse.collections.api.map.ImmutableMap;
import org.eclipse.collections.api.map.MapIterable;
import org.eclipse.collections.api.map.MutableMap;
import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.eclipse.collections.api.set.MutableSet;
import org.eclipse.collections.api.set.SetIterable;
import org.eclipse.collections.api.tuple.Pair;
import org.eclipse.collections.impl.factory.Lists;
import org.eclipse.collections.impl.tuple.Tuples;

import com.google.protobuf.CodedOutputStream;

import se.l4.exofind.engine.NodeState;
import se.l4.exofind.engine.errors.ErrorMessage;
import se.l4.exofind.engine.errors.ErrorType;
import se.l4.exofind.engine.errors.Location;
import se.l4.exofind.engine.errors.ObjectLocation;
import se.l4.exofind.engine.errors.ValidationException;
import se.l4.exofind.engine.index.analysis.SynonymOverlay;
import se.l4.exofind.engine.index.analysis.TypoExclusions;
import se.l4.exofind.engine.index.locales.LocaleSupport;
import se.l4.exofind.engine.index.locales.Locales;
import se.l4.exofind.engine.index.schema.DefinitionCompatibility;
import se.l4.exofind.engine.index.schema.Field;
import se.l4.exofind.engine.index.schema.IndexDef;
import se.l4.exofind.engine.index.schema.IndexFeatures;
import se.l4.exofind.engine.index.schema.IndexSchema;
import se.l4.exofind.engine.index.schema.RankingConfig;
import se.l4.exofind.engine.index.schema.RankingOverride;
import se.l4.exofind.engine.index.settings.FieldSettings;
import se.l4.exofind.engine.index.settings.QuerySynonyms;
import se.l4.exofind.engine.index.settings.QueryTypoExclusions;
import se.l4.exofind.engine.index.settings.SearchSettings;
import se.l4.exofind.engine.index.state.LocalCopy;
import se.l4.exofind.engine.index.state.StateSync;
import se.l4.exofind.engine.index.state.SyncConflictException;
import se.l4.exofind.engine.index.state.SyncIncompatibleException;
import se.l4.exofind.engine.logging.Log;
import se.l4.exofind.engine.metrics.RequestMetrics;
import se.l4.exofind.engine.query.AndQuery;
import se.l4.exofind.engine.query.BoostQuery;
import se.l4.exofind.engine.query.Facet;
import se.l4.exofind.engine.query.FieldQuery;
import se.l4.exofind.engine.query.FuseQuery;
import se.l4.exofind.engine.query.KnnQuery;
import se.l4.exofind.engine.query.NestedQuery;
import se.l4.exofind.engine.query.NotQuery;
import se.l4.exofind.engine.query.OrQuery;
import se.l4.exofind.engine.query.Query;
import se.l4.exofind.engine.query.Rescore;
import se.l4.exofind.engine.query.TextQuery;
import se.l4.exofind.engine.query.SearchRequest;
import se.l4.exofind.engine.query.SearchExplanation;
import se.l4.exofind.engine.query.SearchResult;
import se.l4.exofind.engine.query.SortKey;
import se.l4.exofind.engine.query.SuggestRequest;
import se.l4.exofind.engine.query.SuggestResult;
import se.l4.exofind.engine.storage.DurableFiles;

/**
 * Index represents a single index that can be searched or updated.
 */
public class Index {
	public static final String DEFINITION_FILE = "definition.ef.bin";

	/**
	 * File the change log is kept in while this index tracks its changes,
	 * next to the Lucene files and pushed with them - see
	 * {@link #beginChangeTracking()}.
	 */
	public static final String CHANGES_FILE = "changes.ef.bin";

	private static final ErrorType ERROR_FIELD_NOT_FOUND =
		ErrorType.withCode("document:field_unknown")
			.withStatus(400)
			.withArguments("name")
			.withMessage("Field `{{name}}` does not exist in index");

	private static final ErrorType ERROR_REQUIRED_FIELD_MISSING =
		ErrorType.withCode("document:field_required")
			.withStatus(400)
			.withArguments("name")
			.withMessage("Required field `{{name}}` is missing");

	private static final ErrorType ERROR_LOCALE_NOT_ALLOWED =
		ErrorType.withCode("document:locale_unsupported")
			.withStatus(400)
			.withArguments("name", "locale")
			.withMessage(
				"Field `{{name}}` is not locale specific, but the value carries locale `{{locale}}`"
			);

	private static final ErrorType ERROR_LOCALE_NOT_DECLARED =
		ErrorType.withCode("document:locale_unknown")
			.withStatus(400)
			.withArguments("name", "locale")
			.withMessage(
				"Field `{{name}}` does not hold values in locale `{{locale}}`"
			);

	private static final ErrorType ERROR_NOT_MULTIPLE =
		ErrorType.withCode("document:multiple_unsupported")
			.withStatus(400)
			.withArguments("name")
			.withMessage(
				"Field `{{name}}` holds a single value, but the document gives it several"
			);

	private static final ErrorType ERROR_NOT_MULTIPLE_IN_LOCALE =
		ErrorType.withCode("document:multiple_per_locale_unsupported")
			.withStatus(400)
			.withArguments("name", "locale")
			.withMessage(
				"Field `{{name}}` holds a single value per locale, but the document gives it several in `{{locale}}`"
			);

	private static final ErrorType ERROR_NOT_A_DOCUMENT =
		ErrorType.withCode("document:object_required")
			.withStatus(400)
			.withArguments("name")
			.withMessage(
				"Field `{{name}}` holds documents, but the value given is not one"
			);

	private static final ErrorType ERROR_OBJECT_KEY_DUPLICATE =
		ErrorType.withCode("document:object_key_duplicate")
			.withStatus(400)
			.withArguments("name", "key", "value")
			.withMessage(
				"Field `{{name}}` names `{{key}}` as what tells its values apart, but the "
				+ "document gives two values reading `{{value}}` for it"
			);

	private static final ErrorType ERROR_UNEXPECTED_DOCUMENT =
		ErrorType.withCode("document:object_unsupported")
			.withStatus(400)
			.withArguments("name")
			.withMessage(
				"Field `{{name}}` does not hold documents, but the value given is one"
			);

	private static final ErrorType ERROR_FIELD_INSIDE_OBJECT =
		ErrorType.withCode("document:field_inside_object")
			.withStatus(400)
			.withArguments("name", "path")
			.withMessage(
				"Field `{{name}}` is inside the object `{{path}}`, which is where the document gives its value"
			);

	private static final ErrorType ERROR_PRIMARY_KEY_REQUIRED =
		ErrorType.withCode("document:primary_key_required")
			.withStatus(400)
			.withArguments("name")
			.withMessage(
				"Changing some of the fields of a document needs its primary key in `{{name}}`"
			);

	private static final ErrorType ERROR_UNSUPPORTED_SEARCH_LOCALE =
		ErrorType.withCode("search:locale_unsupported")
			.withStatus(400)
			.withArguments("locale")
			.withMessage(
				"The search asks for locale `{{locale}}` which this version of the engine does not support"
			);

	private static final ErrorType ERROR_DELETE_MATCHES_ALL =
		ErrorType.withCode("document:delete:query_matches_all")
			.withStatus(400)
			.withMessage(
				"The `query` matches every document whatever the index holds; use `all` "
					+ "to remove every document"
			);

	private static final ErrorType ERROR_HITS_FACET_UNSUPPORTED =
		ErrorType.withCode("search:hits:facet_unsupported")
			.withStatus(400)
			.withArguments("field", "path")
			.withMessage(
				"Hits standing for the values of `{{path}}` can count facets over "
					+ "fields of the index and fields inside the path, but `{{field}}` "
					+ "is inside another object"
			);

	private static final ErrorType ERROR_FACET_PREFIX_ON_A_TREE =
		ErrorType.withCode("search:facet:prefix_unsupported")
			.withStatus(400)
			.withArguments("field")
			.withMessage(
				"The values of `{{field}}` are paths through a tree, which a prefix can not pick from"
			);

	private static final Log logger = Log.of(Index.class);

	private static final LocaleSupport DEFAULT_LOCALE_SUPPORT = Locales.getDefault();

	/**
	 * Stands for a document that was removed since the merge reader was opened,
	 * where the reader still answers with the document that was there.
	 */
	private static final byte[] DELETED = new byte[0];

	/**
	 * Stands for a document that was written since the merge reader was
	 * opened by an index that keeps no copy of its documents - there to say the
	 * document is there, for a refresh of its signal fields, where the reader
	 * would not know of it yet.
	 */
	private static final byte[] PRESENT = new byte[0];

	/**
	 * How many buckets the per-document locks are spread over. Two documents in
	 * the same bucket wait for each other, which costs nothing unless they are
	 * being updated at the same moment.
	 */
	private static final int DOCUMENT_LOCKS = 64;

	/**
	 * How much of the documents written since the merge reader was opened is
	 * held in memory before they are forgotten and the reader is reopened for
	 * the next partial update that needs one.
	 */
	private static final long MAX_PENDING_SOURCE_BYTES = 16L * 1024 * 1024;

	/**
	 * What one entry of {@link #pendingSources} is counted as costing beyond
	 * the bytes it holds, so that entries holding no bytes - a removal, or a
	 * document of an index that keeps no copies - are bounded too.
	 */
	private static final long PENDING_ENTRY_OVERHEAD = 64;

	private final NodeState nodeState;

	private final String id;

	/**
	 * Name of the index this is a generation of, which is what ownership is
	 * held by - every generation of a name is written by the same node.
	 */
	private final String indexName;
	private final Path localPath;
	private final StateSync sync;

	/**
	 * Cache the stored fields of documents are read through, shared with every
	 * other index of the node - see {@link DocumentCache} for why it is one
	 * cache and what it holds.
	 */
	private final DocumentCache documentCache;

	/**
	 * The caches a search reads through, shared with every other index of the
	 * node - see {@link SearchCaches} for what each holds.
	 */
	private final SearchCaches caches;

	/**
	 * Decides which narrowing clauses of a search are worth keeping the
	 * matches of in the query cache of the node: those seen more than once in
	 * the recent searches of this index. One per index, so that the traffic
	 * of a busy index does not push what a quiet index repeats out of the
	 * history before it repeats it.
	 */
	private final UsageTrackingQueryCachingPolicy cachingPolicy;

	private final ReadWriteLock syncLock;

	/**
	 * Signalled when a pull ends, for a close waiting for the one that is
	 * running. Uses the write side of {@link #syncLock}, which guards
	 * {@link #pulling}.
	 */
	private final Condition pullDone;

	/**
	 * Gate every change to the contents passes through, separate from
	 * {@link #syncLock} so that holding writes still does not hold searches.
	 * Writes take the read side before the sync lock and a
	 * {@link #holdWrites() hold} takes the write side alone - a holder is free
	 * to commit or push while it holds the gate, which the other order would
	 * deadlock on. A close passes the write side once, so that it does not
	 * start while a hold is up.
	 */
	private final ReentrantReadWriteLock writeGate;

	/**
	 * Which documents have changed since tracking began, or {@code null} while
	 * nothing tracks them. Written under the write lock; read by the write
	 * paths under the read lock.
	 */
	private volatile ChangeLog changeLog;

	private final IndexSchema schema;

	/**
	 * How text is scored, which reads the schema for how much the length of a
	 * value counts against it. Held here so that every searcher and the writer
	 * score the same way, and so that a changed definition is picked up without
	 * anything being rebuilt.
	 */
	private final IndexSimilarity similarity;

	/*
	 * Read as well as written while only the read lock is held, as pushing and
	 * indexing both run there and both move the index between states.
	 */
	private volatile IndexState state;

	/**
	 * Whether a close has begun. Guarded by the write lock of
	 * {@link #syncLock} and read through {@link #isClosing()}. The state moves
	 * to {@link IndexState#CLOSED} only after the close has waited for the
	 * pull and flushed what the instance holds, so nothing may start pulling
	 * or opening in between.
	 */
	private boolean closing;

	/**
	 * Whether a pull is running. Guarded by the write lock of
	 * {@link #syncLock}, and {@link #pullDone} is signalled when it goes
	 * false.
	 *
	 * <p>Separate from {@link IndexState#PULLING} because a pull sets the
	 * state it ended with before it returns. A close waits for the pull
	 * itself, which writes into the local directory.
	 */
	private boolean pulling;

	/**
	 * Guards the pair of {@link #state} and {@link #modifications} for the two
	 * places that touch them while holding the read lock: recording a change
	 * and a push deciding what the index is once it is done. Everything else
	 * that moves the state holds the write lock and so excludes both.
	 */
	private final Object stateLock;

	/**
	 * How many changes have been made to the contents of this index, counted so
	 * that a push can tell whether anything arrived while it ran. A push only
	 * uploads the files of the commit it started from, so a change that arrived
	 * after that leaves the index holding something the remote does not.
	 */
	private long modifications;

	/**
	 * What {@link #modifications} stood at when the last Lucene commit was
	 * taken, which is what a push of that commit carries.
	 */
	private volatile long committedModifications;

	/**
	 * Key under which a Lucene commit records the {@link #visibleCommit()
	 * commit sequence} in its user data. Written into every commit that
	 * carries changes and read back from the commit a copy opens, so it is a
	 * stored format that lasts the life of an index: the key never changes,
	 * and the value is always the decimal sequence.
	 */
	public static final String COMMIT_SEQUENCE_KEY = "exofind.commit";

	/**
	 * The commit sequence the open reader holds, see {@link #visibleCommit()}.
	 * Moved under the write lock of {@link #syncLock}: forward by a commit that
	 * carries changes, and to whatever the pulled commit records by a pull.
	 */
	private volatile long commitSequence;

	/**
	 * Notified each time {@link #commitSequence} moves, so that a read that
	 * waits for a sequence wakes when the searcher holds it.
	 */
	private final Object commitSignal = new Object();

	private IndexDef definition;
	private String definitionVersion;

	/**
	 * Told after every push with the manifest version the push ended at, so
	 * that the version can be reported onward as a hint. {@code null} when
	 * nobody asked. Must return quickly - it is called while the push still
	 * holds the sync lock.
	 */
	private volatile LongConsumer pushListener;

	/**
	 * Major Lucene version the index was created with, as far as this node can
	 * tell. Empty until the index has been pulled, and for one that has nothing
	 * recording a version and no commit to read one from.
	 *
	 * Read outside the lock by {@link #getLuceneCompatibility()}, so that
	 * asking for the status of an index does not wait behind a pull.
	 */
	private volatile OptionalInt luceneCreatedMajor;

	/**
	 * What {@link #luceneCreatedMajor} was last found to mean, kept so that an
	 * index nearing the end of what Lucene reads is said once rather than on
	 * every pull that brings changes.
	 */
	private LuceneCompatibility reportedCompatibility;

	private FSDirectory directory;
	private IndexWriter writer;

	/**
	 * Whether a drop of a writer that Lucene closed is queued on the
	 * maintenance thread, so that a burst of refused writes queues one drop.
	 */
	private final AtomicBoolean lostWriterDropQueued = new AtomicBoolean();

	/**
	 * Keeps a commit that is being pushed from being deleted by a merge
	 * finishing while the push is still reading its files. Belongs to the
	 * writer it was created with, so it is replaced along with it.
	 */
	private SnapshotDeletionPolicy snapshots;

	private IndexReader reader;

	/**
	 * Whether the reader in use is the empty one opened for a directory that
	 * held no commit. The reader answers no hits and nothing about the
	 * directory changes when the first commit arrives, so the next pull reopens
	 * whether or not it brought anything itself.
	 */
	private volatile boolean readerWithoutCommit;

	/**
	 * Whether what this instance holds may still be pushed. Set when a writer
	 * opens on a claim the remote accepted, and cleared when the node lost the
	 * index without choosing to hand it over - a successor may already be
	 * writing it, so what is here is dropped instead.
	 *
	 * <p>A handover this node chose keeps it set. The node has already stopped
	 * holding the index by the time such a flush runs, but the claim in the
	 * table is still this node's and the successor is waiting for the flush,
	 * which is what makes the push both allowed and necessary.
	 */
	private volatile boolean mayPush;

	/**
	 * How many times {@link #revokeWriting()} was called. A pull reads it
	 * before it claims the writer and again after the writer opens. A change
	 * means that the claim may have been taken while the pull made it, so the
	 * pull does not let {@link #mayPush} stand on that claim.
	 */
	private final AtomicLong revocations = new AtomicLong();

	/**
	 * How many times the owner of this instance revoked the index, see
	 * {@link #followRevocations(LongSupplier)}. Counts nothing until set.
	 */
	private volatile LongSupplier ownerRevocations = () -> 0;

	/**
	 * The {@link #revocationCount()} when the writer claimed the index. While
	 * the count stays the same, no revocation has happened since the claim.
	 */
	private volatile long claimRevocations;

	private final IndexSearcherManager searcherManager;

	/**
	 * The threads a search spreads over besides the one that asked for it,
	 * see {@link SearchThreads}. Handed to every searcher opened over the
	 * reader of this index, and to the collecting and counting done here
	 * outside Lucene's own search.
	 */
	private final SearchThreads searchThreads;

	/**
	 * Prepares every reader this index opens for counting facets before the
	 * first search asks, see {@link FacetWarmer}. Told each time
	 * {@link #searcherManager} is handed a new searcher.
	 */
	private final FacetWarmer facetWarmer;

	/**
	 * Finds the documents of the index among the values of object fields,
	 * caching the answer per segment. Held here so the cache lives as long as
	 * the index rather than a single search.
	 */
	private final BitSetProducer nestedParents;

	/**
	 * Runs the background work of this index - the expiry of searchers that
	 * have been replaced by a newer one, and the commits it makes on its own.
	 * Owned by this index so that closing it also stops the thread.
	 */
	private final ScheduledExecutorService maintenanceExecutor;

	/**
	 * Commits this index without being asked to, following the policy it was
	 * opened with.
	 */
	private final IndexCommitManager commitManager;

	/**
	 * Where commits, pushes and pulls are reported. Never null - an index
	 * outside a node gets {@link RequestMetrics#none()}.
	 */
	private final RequestMetrics metrics;

	/**
	 * Segment size in bytes under which Lucene merges segments of this index
	 * toward that size, ahead of its usual tiers. Empty leaves Lucene's
	 * default floor.
	 */
	private final OptionalLong mergeFloorSegment;

	/**
	 * Guards {@link #pendingSources}, {@link #mergeReader} and
	 * {@link #mergeReaderStale}, which a partial update reads and every write
	 * updates - all of them while only the read lock of the index is held.
	 */
	private final Object mergeLock;

	/**
	 * One lock per bucket of primary keys, held while a document is read and
	 * written back, so that two partial updates of the same document can not
	 * each merge into what was there before the other. A removal by query
	 * holds all of them.
	 */
	private final ReentrantLock[] documentLocks;

	/**
	 * The stored copy of every document written since {@link #mergeReader} was
	 * opened, by primary key, holding {@link #DELETED} for one that was
	 * removed. What is not here is in the reader, which is what lets a partial
	 * update read the document it changes without the reader being reopened for
	 * every write.
	 */
	private final Map<BytesRef, byte[]> pendingSources;

	/**
	 * The values of the signal fields of every document written or refreshed
	 * since {@link #mergeReader} was opened, by primary key and then by field,
	 * holding {@code null} for a field the document holds no value for. Kept
	 * beside {@link #pendingSources} because the copy leaves the signal fields
	 * out, and a refresh writes no copy at all. Forgotten together with the
	 * sources.
	 */
	private final Map<BytesRef, MutableMap<String, Object>> pendingSignals;

	/**
	 * How much {@link #pendingSources} is holding. Growing past
	 * {@link #MAX_PENDING_SOURCE_BYTES} drops what is remembered rather than
	 * reopening there and then, so an index that is only written to never pays
	 * for a reader nothing reads.
	 */
	private long pendingSourceBytes;

	/**
	 * Reads what the writer holds, including what has not been committed. Only
	 * partial updates read it, and searches never do - a search answers from
	 * the last commit. Opened when a partial update first needs it.
	 */
	private DirectoryReader mergeReader;

	/**
	 * Whether the index has been written in a way {@link #pendingSources} could
	 * not record, so the reader has to be reopened before it is read again.
	 */
	private boolean mergeReaderStale;

	/**
	 * Open an index that only commits when it is asked to.
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync
	) {
		this(nodeState, name, localPath, sync, CommitPolicy.disabled());
	}

	/**
	 * Open an index that reads stored fields straight from Lucene, without a
	 * document cache.
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy
	) {
		this(nodeState, name, localPath, sync, commitPolicy, DocumentCache.disabled());
	}

	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache
	) {
		this(nodeState, name, localPath, sync, commitPolicy, documentCache, RequestMetrics.none());
	}

	/**
	 * Open an index that reports what it does to a node's metrics.
	 *
	 * @param metrics
	 *   told about commits, pushes and pulls. {@link RequestMetrics#none()}
	 *   for an index opened outside a node
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache,
		RequestMetrics metrics
	) {
		this(
			nodeState,
			name,
			localPath,
			sync,
			commitPolicy,
			documentCache,
			metrics,
			OptionalLong.empty()
		);
	}

	/**
	 * Open an index whose searches run on the thread that asks for them, and
	 * whose readers are not prepared for facets ahead of the first search.
	 *
	 * @param mergeFloorSegment
	 *   segment size in bytes under which Lucene merges segments toward that
	 *   size, ahead of its usual tiers. Empty leaves Lucene's default floor
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache,
		RequestMetrics metrics,
		OptionalLong mergeFloorSegment
	) {
		this(
			nodeState,
			name,
			localPath,
			sync,
			commitPolicy,
			documentCache,
			metrics,
			mergeFloorSegment,
			SearchThreads.inline(),
			FacetWarmer.none()
		);
	}

	/**
	 * Open an index whose readers are not prepared for facets ahead of the
	 * first search.
	 *
	 * @param mergeFloorSegment
	 *   segment size in bytes under which Lucene merges segments toward that
	 *   size, ahead of its usual tiers. Empty leaves Lucene's default floor
	 * @param searchThreads
	 *   the threads a search may spread over besides its own, see
	 *   {@link SearchThreads}
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache,
		RequestMetrics metrics,
		OptionalLong mergeFloorSegment,
		SearchThreads searchThreads
	) {
		this(
			nodeState,
			name,
			localPath,
			sync,
			commitPolicy,
			documentCache,
			metrics,
			mergeFloorSegment,
			searchThreads,
			FacetWarmer.none()
		);
	}

	/**
	 * Open an index whose searches read through caches of the default sizes,
	 * shared with nothing.
	 *
	 * @param mergeFloorSegment
	 *   segment size in bytes under which Lucene merges segments toward that
	 *   size, ahead of its usual tiers. Empty leaves Lucene's default floor
	 * @param searchThreads
	 *   the threads a search may spread over besides its own, see
	 *   {@link SearchThreads}
	 * @param facetWarmer
	 *   prepares every reader this index opens for counting facets before the
	 *   first search asks, see {@link FacetWarmer}
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache,
		RequestMetrics metrics,
		OptionalLong mergeFloorSegment,
		SearchThreads searchThreads,
		FacetWarmer facetWarmer
	) {
		this(
			nodeState,
			name,
			localPath,
			sync,
			commitPolicy,
			documentCache,
			metrics,
			mergeFloorSegment,
			searchThreads,
			facetWarmer,
			SearchCaches.defaults()
		);
	}

	/**
	 * @param mergeFloorSegment
	 *   segment size in bytes under which Lucene merges segments toward that
	 *   size, ahead of its usual tiers. Empty leaves Lucene's default floor
	 * @param searchThreads
	 *   the threads a search may spread over besides its own, see
	 *   {@link SearchThreads}
	 * @param facetWarmer
	 *   prepares every reader this index opens for counting facets before the
	 *   first search asks, see {@link FacetWarmer}
	 * @param caches
	 *   the caches a search reads through, shared with every other index of
	 *   the node, see {@link SearchCaches}
	 */
	public Index(
		NodeState nodeState,
		String name,
		Path localPath,
		StateSync sync,
		CommitPolicy commitPolicy,
		DocumentCache documentCache,
		RequestMetrics metrics,
		OptionalLong mergeFloorSegment,
		SearchThreads searchThreads,
		FacetWarmer facetWarmer,
		SearchCaches caches
	) {
		this.metrics = metrics;
		this.mergeFloorSegment = mergeFloorSegment;
		this.searchThreads = searchThreads;
		this.facetWarmer = facetWarmer;
		this.nodeState = nodeState;
		this.id = name;
		this.indexName = IndexName.parse(name).index();
		this.localPath = localPath;
		this.sync = sync;
		this.documentCache = documentCache;
		this.caches = caches;
		this.cachingPolicy = new UsageTrackingQueryCachingPolicy();

		this.schema = new IndexSchema();
		this.similarity = new IndexSimilarity(schema);
		this.syncLock = new ReentrantReadWriteLock();
		this.pullDone = syncLock.writeLock().newCondition();
		this.writeGate = new ReentrantReadWriteLock();
		this.stateLock = new Object();

		this.mergeLock = new Object();
		this.pendingSources = new HashMap<>();
		this.pendingSignals = new HashMap<>();
		this.documentLocks = new ReentrantLock[DOCUMENT_LOCKS];
		for(var i = 0; i < documentLocks.length; i++) {
			this.documentLocks[i] = new ReentrantLock();
		}

		this.state = IndexState.NEEDS_PULL;

		this.definition = IndexDef.getDefaultInstance();
		this.definitionVersion = version(this.definition);

		this.luceneCreatedMajor = OptionalInt.empty();
		this.reportedCompatibility = LuceneCompatibility.UNKNOWN;

		this.maintenanceExecutor = Executors.newScheduledThreadPool(1);
		this.searcherManager =
			new IndexSearcherManager(Duration.ofMinutes(5), maintenanceExecutor);
		this.commitManager =
			new IndexCommitManager(this, maintenanceExecutor, commitPolicy, metrics);

		this.nestedParents = new QueryBitSetProducer(NestedDocuments.parentsQuery());
	}

	public String getId() {
		return id;
	}

	/**
	 * The searchers of this index, for a test that reads what the latest
	 * reader holds.
	 */
	IndexSearcherManager searcherManager() {
		return searcherManager;
	}

	/**
	 * Get if this index is read-only, which is decided per name - this node
	 * may write some indexes and only read others.
	 *
	 * @return
	 */
	public boolean isReadOnly() {
		return !nodeState.isIndexer(indexName);
	}

	/**
	 * Get whether this index keeps a copy of each document as it was given.
	 *
	 * <p>Says what the definition asks for now rather than what every document
	 * in the index has: turning the copies on does not write them for the
	 * documents that are already there.
	 *
	 * @return
	 */
	public boolean isSourceStored() {
		return schema.isSourceStored();
	}

	/**
	 * Have a listener told after every push, with the manifest version the
	 * push ended at, which is how the version is reported onward as a hint.
	 * One listener at a time, set when the index is opened.
	 *
	 * @param listener
	 */
	public void onPushed(LongConsumer listener) {
		this.pushListener = listener;
	}

	/**
	 * Get the version of the manifest this node's copy was last synchronized
	 * at, whether it was pulled or pushed. Empty when nothing recorded one.
	 * A copy already at the version a writer reported has no reason to ask
	 * the remote for the manifest.
	 *
	 * @return
	 */
	public OptionalLong getSyncedManifestVersion() {
		return sync.syncedVersion();
	}

	/**
	 * Get the commit sequence the searches of this instance answer from.
	 *
	 * <p>The sequence counts the Lucene commits of a generation that carried
	 * changes, from one, and is recorded in every such commit under
	 * {@link #COMMIT_SEQUENCE_KEY}. The writer moves it forward at every
	 * commit that changes something, and a copy pulled elsewhere reads it out
	 * of the commit it opens, so the number says the same thing on every node
	 * and across the writer sessions of the generation. A sequence at or above
	 * the one a {@link Change#landsIn() change lands in} means the searcher
	 * holds that change.
	 *
	 * @return
	 *   the sequence, zero while the copy holds no commit
	 */
	public long visibleCommit() {
		return commitSequence;
	}

	/**
	 * Wait until the searcher holds a commit sequence, or until a time has
	 * passed. Wakes as soon as a commit or a pull of this instance moves the
	 * sequence, so a caller that waits on the writer sees the commit at once
	 * instead of at its next check.
	 *
	 * @param commit
	 *   the sequence to wait for
	 * @param timeout
	 *   the longest time to wait
	 * @return
	 *   whether the searcher holds the sequence
	 * @throws InterruptedException
	 *   if the thread is interrupted while it waits
	 */
	public boolean awaitVisibleCommit(long commit, Duration timeout) throws InterruptedException {
		var deadline = System.nanoTime() + timeout.toNanos();
		synchronized(commitSignal) {
			while(commitSequence < commit) {
				var remaining = deadline - System.nanoTime();
				if(remaining <= 0) {
					return false;
				}

				TimeUnit.NANOSECONDS.timedWait(commitSignal, remaining);
			}

			return true;
		}
	}

	private void signalCommitSequence() {
		synchronized(commitSignal) {
			commitSignal.notifyAll();
		}
	}

	/**
	 * Begin a change, for a caller that wants to know which commit it lands
	 * in. Close the change once every write of it has been made.
	 *
	 * <p>The change holds the read lock a write holds, so no commit runs while
	 * it is open and the commit the writes land in is settled: the next one,
	 * when a write changed something. Keep a change to one document or one
	 * request-sized batch, as the commits of the generation wait for it.
	 *
	 * @return
	 *   the change, to be closed by the thread that began it
	 */
	public Change beginChange() {
		syncLock.readLock().lock();

		long before;
		synchronized(stateLock) {
			before = modifications;
		}

		return new Change(before);
	}

	/**
	 * A change begun with {@link #beginChange()}: the writes made while it is
	 * open, and the commit they land in.
	 */
	public final class Change implements AutoCloseable {
		private final long before;

		private Change(long before) {
			this.before = before;
		}

		/**
		 * Get the commit sequence at which the writes made so far are
		 * searchable: the next commit when something was changed, and the
		 * commit already open when nothing was. Counted over every write to
		 * the generation, so a change that removed nothing while another
		 * thread wrote answers the next commit, which that other write makes
		 * certain to come.
		 *
		 * @return
		 */
		public long landsIn() {
			synchronized(stateLock) {
				return modifications != before ? commitSequence + 1 : commitSequence;
			}
		}

		@Override
		public void close() {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Ask for the changes waiting to be committed to be committed now rather
	 * than at the next trigger, for a caller waiting on a commit sequence this
	 * writer has not reached. Does nothing on a copy that does not write, and
	 * nothing more often than the commit manager allows.
	 */
	public void commitSoon() {
		if(isReadOnly()) {
			return;
		}

		commitManager.commitSoon();
	}

	/**
	 * Read the commit sequence out of the user data of a commit, which is
	 * nothing for a commit written before sequences were recorded.
	 */
	private static long commitSequenceOf(Map<String, String> userData) {
		var value = userData.get(COMMIT_SEQUENCE_KEY);
		if(value == null) {
			return 0;
		}

		try {
			return Long.parseLong(value);
		} catch(NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Pull changes to this index from the remote.
	 */
	public void pull() {
		IndexState startState;
		boolean releasedWriter;

		syncLock.writeLock().lock();
		try {
			if(state == IndexState.PULLING) {
				/*
				 * A pull is already running and will end with the index holding
				 * whatever the remote has, which is what this call is after.
				 */
				return;
			}

			if(isClosing()) {
				/*
				 * Pulling would write into the directory of an instance that
				 * has been retired, next to the instance that replaced it.
				 */
				return;
			}

			if(!isReadOnly() && state != IndexState.NEEDS_PULL) {
				/*
				 * When an index is not read-only it will only be automatically
				 * pulled when it is first created.
				 */
				return;
			}

			if(writer != null && mayPush() && state != IndexState.NEEDS_PULL) {
				/*
				 * The node handed the index over by choice, and the flush of
				 * the handover has not run yet. The node state already says
				 * that the node does not hold the index, but this writer holds
				 * acknowledged documents that only the flush puts on the
				 * remote. A pull here rolls them back, and the flush then finds
				 * nothing to push. Only reopen lets this writer go: it marks
				 * the index as needing a pull after the flush.
				 */
				return;
			}

			startState = state;
			state = IndexState.PULLING;

			/*
			 * The writer goes before anything is downloaded, and not after the
			 * files have landed. Rolling one back removes every file in the
			 * directory its commit does not name, and a pull downloads files
			 * with those names.
			 */
			releasedWriter = writer != null;
			if(releasedWriter) {
				/*
				 * A writer without the right to push had its claim taken. A
				 * commit it made after the last push can never reach the
				 * remote, and a reader opens the newest local commit. Given
				 * up here, and the pull below puts back what the remote holds.
				 */
				var revoked = !mayPush();
				releaseWriter();
				if(revoked) {
					sync.dropUnpushedChanges();
				}
			}

			/*
			 * Set last, so a failure above does not leave a close waiting for a
			 * pull that never ran.
			 */
			pulling = true;
		} finally {
			syncLock.writeLock().unlock();
		}

		try {
			pullChanges(startState, releasedWriter);
		} finally {
			/*
			 * Signalled once the pull has stopped writing into the local
			 * directory. A close waits for this before it lets the directory go
			 * to the next instance.
			 */
			syncLock.writeLock().lock();
			try {
				pulling = false;
				pullDone.signalAll();
			} finally {
				syncLock.writeLock().unlock();
			}
		}
	}

	/**
	 * Bring the local copy up to what the remote holds, and open what arrived.
	 * Called by {@link #pull()} with the index in {@link IndexState#PULLING},
	 * and decides the state the index is left in.
	 *
	 * @param startState
	 *   state the index was in before the pull, which it goes back to when
	 *   nothing was downloaded
	 * @param releasedWriter
	 *   whether a writer was released before the download, in which case only
	 *   this call opens the next one
	 */
	private void pullChanges(IndexState startState, boolean releasedWriter) {
		/*
		 * Perform the pull outside the lock so normal operations can continue
		 * while synchronization is in progress.
		 */
		var started = System.nanoTime();
		boolean hasChanges;
		try {
			hasChanges = this.sync.pull();
			metrics.recordPull(System.nanoTime() - started, true);

			if(startState == IndexState.NEEDS_PULL || releasedWriter || readerWithoutCommit) {
				// At start no changes may be pulled but an out of date index
				// should be treated as having changes. So is an index whose
				// writer was let go above, as only the reopen below opens the
				// next one
				hasChanges = true;
			}
		} catch(SyncIncompatibleException e) {
			metrics.recordPull(System.nanoTime() - started, false);

			/*
			 * The refusal happened before anything was downloaded, so trying
			 * again costs no more than an up to date index does and the index
			 * recovers on its own if the remote is ever replaced. What it does
			 * not do is get better with time, so it is said once rather than
			 * every interval for as long as the index exists.
			 */
			syncLock.writeLock().lock();
			try {
				if(isClosing()) {
					return;
				}

				if(state != IndexState.INCOMPATIBLE) {
					logger.atError()
						.addKeyValue("index", id)
						.addKeyValue("luceneCreatedMajor", e.getCreatedMajor())
						.log(
							"Index can not be read by this build; " + e.getMessage()
								+ ". Reindex the documents into a new index to recover them"
						);
				}

				state = IndexState.INCOMPATIBLE;
			} finally {
				syncLock.writeLock().unlock();
			}
			return;
		} catch(IOException | RuntimeException e) {
			/*
			 * Unchecked failures too, such as a manifest that names a file
			 * this file system can not hold. The state is PULLING, which every
			 * later pull and reopen passes over, so a failure that left it so
			 * would stop the index from ever being pulled again.
			 */
			if(e instanceof SyncConflictException) {
				metrics.recordConflict("pull");
			}

			metrics.recordPull(System.nanoTime() - started, false);

			logger.atError()
				.addKeyValue("index", id)
				.setCause(e)
				.log("Failed to pull index; " + e.getMessage());

			/*
			 * A failed pull leaves the local copy as it was, so the index goes
			 * back to the state it was in rather than staying halfway through a
			 * pull that nothing will finish. Unless the index was closed or is
			 * being closed, where the close decides the state, or its writer
			 * was let go above, as only another pull opens the next one.
			 */
			syncLock.writeLock().lock();
			try {
				if(!isClosing()) {
					state = releasedWriter ? IndexState.NEEDS_PULL : startState;
				}
			} finally {
				syncLock.writeLock().unlock();
			}
			return;
		}

		syncLock.writeLock().lock();
		try {
			if(isClosing()) {
				/*
				 * Closed, or being closed, while the pull ran. The pulled files
				 * are on disk for the instance that replaces this one, but
				 * nothing may be opened here anymore.
				 */
				return;
			}

			if(!hasChanges) {
				// No changes were pulled
				state = IndexState.USABLE;
				return;
			}

			var def = readDefinition();
			if(def == null) {
				// Failed to read the definition, the index is in an invalid state
				state = IndexState.NEEDS_PULL; // TODO: State for invalid index?
				return;
			}

			if(def.getSerializedSize() == 0 && holdsCommittedDocuments()) {
				/*
				 * Every definition written here sets the source mode, so an
				 * empty one is a file that is missing or that a crash left
				 * empty. The documents of the commit were written under a
				 * definition, and opening them under an empty one serves an
				 * index with no fields. A writer would also push a manifest
				 * that names no definition. The next pull downloads the
				 * definition again. A commit without documents is left to
				 * open: a writer that closes before the definition arrives
				 * commits and pushes one.
				 */
				logger.atError()
					.addKeyValue("index", id)
					.log(
						"The local copy holds documents but no definition, downloading"
							+ " the definition again on the next pull"
					);

				sync.repairOnNextPull();
				state = IndexState.NEEDS_PULL;
				return;
			}

			try {
				schema.setDefinition(def);
			} catch(ValidationException e) {
				/*
				 * The definition was written by a version of the engine that
				 * can do something this one can not. Opening the index anyway
				 * would index and answer without whatever is missing, so it is
				 * left closed until this node is upgraded and pulls again.
				 */
				logger.atError()
					.addKeyValue("index", id)
					.log("Cannot use index definition; " + e.getMessage());

				state = IndexState.UNSUPPORTED;
				return;
			}

			this.definition = def;
			this.definitionVersion = version(def);

			if(this.directory == null) {
				this.directory = FSDirectory.open(localPath);
			}

			/*
			 * Checked before the writer or the reader is opened, as opening
			 * either is what Lucene refuses on, and it does so with a plain
			 * IOException that would send the index back to being pulled again.
			 */
			if(!refreshLuceneCompatibility().isReadable()) {
				state = IndexState.INCOMPATIBLE;
				return;
			}

			/*
			 * The in-memory log belongs to the state the pulled files replace,
			 * so what is recorded from here on comes from the log the pull
			 * brought. Reading it back here rather than leaving it to
			 * beginChangeTracking is what makes a node that gains an index a
			 * reindex is filling record from its first write: the job that
			 * resumes here runs on another thread, and everything written
			 * before it starts would be in the source and in no log.
			 */
			this.changeLog = null;
			if(!isReadOnly()) {
				var changes = localPath.resolve(CHANGES_FILE);
				if(Files.exists(changes)) {
					try {
						this.changeLog = ChangeLog.load(changes);
					} catch(IOException e) {
						/*
						 * Opened untracked rather than with an empty log, which
						 * would say that nothing had changed. The job the log
						 * belongs to reads the same bytes and fails on them, so
						 * the reason reaches its record.
						 */
						logger.atError()
							.addKeyValue("index", id)
							.setCause(e)
							.log("Could not read the change log; " + e.getMessage());
					}
				}
			}

			/*
			 * Read from the commit on disk before anything opens it, so that
			 * what the readers and writers below answer from carries the
			 * sequence it was committed under - on a pull as much as on the
			 * first open. A directory holding no commit stands at nothing.
			 */
			this.commitSequence = DirectoryReader.indexExists(directory)
				? commitSequenceOf(SegmentInfos.readLatestCommit(directory).getUserData())
				: 0;
			signalCommitSequence();

			if(isReadOnly()) {
				/*
				 * An index that has never been committed has no segments for
				 * Lucene to open - a definition is written and pushed before
				 * any document is indexed, so a node that is not the indexer
				 * sees this for every index between its creation and its first
				 * commit. It holds no documents rather than being broken, so it
				 * is read through a reader with nothing in it and answers
				 * searches with no hits until a commit arrives to open.
				 */
				if(DirectoryReader.indexExists(directory)) {
					this.reader = DirectoryReader.open(directory);
					this.readerWithoutCommit = false;
				} else if(sync.hasSyncedCommit()) {
					/*
					 * The copy that was synchronized holds a commit, so the
					 * directory lost files. An empty reader here answers
					 * searches with no hits while the remote holds the
					 * documents. The index is pulled again instead, and the
					 * pull downloads the missing files.
					 */
					throw new IndexNotFoundException(
						"The local copy holds no commit, but its manifest names one"
					);
				} else {
					this.reader = new MultiReader();
					this.readerWithoutCommit = true;
				}

				// Nothing is held here anymore, and the next writer claims anew
				this.mayPush = false;
			} else {
				// This is a writeable index, reopen the writer
				this.snapshots =
					new SnapshotDeletionPolicy(new KeepOnlyLastCommitDeletionPolicy());

				var config = new IndexWriterConfig(new StandardAnalyzer());
				config.setIndexDeletionPolicy(snapshots);
				config.setCodec(new IndexCodec(schema));
				config.setSimilarity(similarity);

				if(mergeFloorSegment.isPresent()) {
					/*
					 * Every commit flushes a segment, and frequent commits flush
					 * small ones. A raised floor merges them into floor-sized
					 * segments sooner, so a push carries fewer small files.
					 */
					var mergePolicy = new TieredMergePolicy();
					mergePolicy.setFloorSegmentMB(
						mergeFloorSegment.getAsLong() / (double) (1 << 20)
					);
					config.setMergePolicy(mergePolicy);
				}

				if(sync.hasSyncedCommit()) {
					/*
					 * The copy that was synchronized holds a commit, so one has
					 * to be here. Allowed to create an index where it finds
					 * none, Lucene would open an empty one and the next push
					 * would write it over the remote. Append mode reports the
					 * missing commit as an error instead.
					 */
					config.setOpenMode(OpenMode.APPEND);
				}

				/*
				 * The right to write is claimed before the writer opens, and not
				 * before the first push. From here on this instance answers
				 * writes, and the claim is what refuses the node it took the
				 * index over from - which goes on pushing until something
				 * refuses it. Made after everything the record of the last
				 * synchronization decides has been read, as the claim replaces
				 * that record.
				 */
				long revocationsAtClaim;
				do {
					/*
					 * A revoke that arrives while the claim is made can be for
					 * that claim. The reopen it queues finds the index PULLING
					 * and does nothing, so the node can take the index back
					 * before anything replaces this writer. The claim is made
					 * again for a node that holds the index, as a successor can
					 * have written in between.
					 */
					revocationsAtClaim = revocationCount();
					sync.claimWriter();
				} while(revocationCount() != revocationsAtClaim && !isReadOnly());

				this.writer = new IndexWriter(directory, config);
				this.reader = DirectoryReader.open(writer);
				this.readerWithoutCommit = false;

				/*
				 * The claim above went through, so nothing else is writing the
				 * remote and what this writer takes on may be pushed - until the
				 * node is told the index was taken away again. The count is read
				 * after the write: revokeWriting takes the lock of neither side,
				 * and a revoke that lands between a read and the write would be
				 * overwritten.
				 */
				this.claimRevocations = revocationsAtClaim;
				this.mayPush = true;
				if(revocationCount() != revocationsAtClaim) {
					this.mayPush = false;
				}
			}

			/*
			 * The searcher manager takes over the reader that was in use, and
			 * closes it once the searches still holding it are done.
			 */
			searcherManager.refreshLatest(newSearcher(reader));

			state = IndexState.USABLE;

			if(!readerWithoutCommit) {
				facetWarmer.warm(this);
			}
		} catch(IOException | RuntimeException e) {
			logger.atError()
				.addKeyValue("index", id)
				.setCause(e)
				.log("Failed to reopen index after pull; " + e.getMessage());

			/*
			 * The local files have been updated but could not be opened, which
			 * pulling them again is the only way out of. Leaving the index in
			 * PULLING would mean nothing ever tries. Unchecked failures count
			 * the same, as the Lucene writer and reader throw them for files
			 * they can not open.
			 */
			state = IndexState.NEEDS_PULL;
		} finally {
			syncLock.writeLock().unlock();
		}
	}

	/**
	 * Let the Lucene writer go, dropping whatever it has not committed. Called
	 * before a pull downloads into the directory the writer holds, so that the
	 * files it brings survive.
	 *
	 * <p>A rollback restores the directory to the last commit the writer made.
	 * It deletes every {@code segments} file and segment file the commit does
	 * not name, and a pull downloads files with those names. A writer rolled
	 * back after a pull therefore deletes the copy that was pulled, and leaves
	 * a directory holding no commit, or one holding files of two writers.
	 *
	 * <p>Called while the write lock is held, and only where the state stops
	 * writes from arriving: the index has no writer until the pull opens the
	 * next one.
	 */
	private void releaseWriter() {
		/*
		 * Opened from the writer that is about to go, and what it says is about
		 * local state the pull replaces either way.
		 */
		closeMergeReader();

		try {
			this.writer.rollback();
		} catch(IOException | RuntimeException e) {
			/*
			 * Lucene closes a writer whose rollback fails, so the directory and
			 * the lock on it are free either way, and the pull downloads the
			 * files a half finished rollback removed. Only what the rollback
			 * may have taken with it is left to report.
			 */
			logger.atError()
				.addKeyValue("index", id)
				.setCause(e)
				.log("Could not roll the index writer back before pulling; " + e.getMessage());
		}

		this.writer = null;
		this.snapshots = null;
	}

	/**
	 * Get whether Lucene closed a writer on its own. Lucene does this when one
	 * of its own writes fails, such as a flush or a merge on a full disk. It
	 * rolls the writer back to its last commit, and the writer then refuses
	 * every write and every commit.
	 */
	private static boolean isLost(IndexWriter writer) {
		return writer.getTragicException() != null || !writer.isOpen();
	}

	/**
	 * Let go of a writer that Lucene closed on its own, and mark the index as
	 * needing a pull. The pull opens a new writer over the last commit, so the
	 * index takes writes again when the disk accepts files again. Without
	 * this, the closed writer stays in place and refuses writes until the
	 * process restarts.
	 *
	 * <p>Called with the write lock held, so no write is between its check and
	 * the Lucene writer.
	 *
	 * @param failure
	 *   the failure that found the writer closed, or {@code null}. Logged when
	 *   Lucene kept no failure of its own
	 */
	private void dropLostWriter(Throwable failure) {
		long dropped;
		synchronized(stateLock) {
			dropped = modifications - committedModifications;
		}

		var tragedy = writer.getTragicException();
		var cause = tragedy != null ? tragedy : failure;

		/*
		 * Lucene already dropped these changes in its rollback. The error is
		 * the only record of them: the clients that sent them got an answer
		 * and keep no list of what to send again.
		 */
		var event = logger.atError()
			.addKeyValue("index", id)
			.addKeyValue("droppedChanges", dropped);
		if(cause != null) {
			event = event.setCause(cause);
		}

		event.log(
			"Lucene closed the writer of index `" + id + "` after a write failed, "
				+ dropped + " acknowledged changes that were not committed are lost;"
				+ " the index opens again from its last commit when it is pulled"
				+ (cause != null ? "; " + cause.getMessage() : "")
		);

		releaseWriter();

		synchronized(stateLock) {
			state = IndexState.NEEDS_PULL;
		}
	}

	/**
	 * Queue {@link #dropLostWriter(Throwable)} on the maintenance thread, for
	 * a write that found the writer closed. Writes hold the read lock and
	 * cannot take the write lock that the drop needs.
	 */
	private void queueLostWriterDrop() {
		if(!lostWriterDropQueued.compareAndSet(false, true)) {
			return;
		}

		try {
			maintenanceExecutor.execute(() -> {
				lostWriterDropQueued.set(false);

				syncLock.writeLock().lock();
				try {
					if(!isClosing() && writer != null && isLost(writer)) {
						dropLostWriter(null);
					}
				} finally {
					syncLock.writeLock().unlock();
				}
			});
		} catch(RejectedExecutionException e) {
			// The index closed, and the close lets the writer go
			lostWriterDropQueued.set(false);
		}
	}

	/**
	 * Open a searcher over a reader: it scores with the similarity of this
	 * index, it ranks its slices on the search threads of the node, it keeps
	 * what a cacheable clause matches in the query cache of the node under
	 * the caching policy of this index, it looks a term up through the term
	 * states cache of the node, and it stops collecting when the thread
	 * searching has run out of time.
	 *
	 * @see SearchDeadline
	 * @see SearchThreads
	 * @see SearchCaches
	 * @see TermStatesSearcher
	 */
	private IndexSearcher newSearcher(IndexReader reader) {
		var searcher = new TermStatesSearcher(reader, searchThreads.executor(), caches.termStates());
		searcher.setSimilarity(similarity);
		searcher.setQueryCache(caches.queryCache());
		searcher.setQueryCachingPolicy(cachingPolicy);

		/*
		 * One searcher answers many requests at once, so the timeout reads the
		 * budget of the thread that collects. Setting a deadline here would
		 * bound every request from the moment the searcher opened.
		 */
		searcher.setTimeout(SearchDeadline.INSTANCE);

		return searcher;
	}

	/**
	 * Reopen this index to match whether this node may write to it, dropping
	 * anything uncommitted and taking the remote state as what to continue
	 * from. Called when the node gains or loses the indexer role, which
	 * changes which mode the Lucene directory has to be open in. An index
	 * already open in the mode the node holds it in is left as it is.
	 */
	public void reopen() {
		reopen(false);
	}

	/**
	 * Reopen this index to match whether this node may write to it, taking
	 * the remote state as what to continue from. An index already open in the
	 * mode the node holds it in is left as it is.
	 *
	 * <p>An interrupt of the calling thread does not stop the commit and the
	 * push of a handover. The reopen finishes them and continues with the
	 * interrupt still set.
	 *
	 * @param flushFirst
	 *   whether an index being reopened out of writing commits and pushes
	 *   what it holds before the reopen, instead of it being dropped - for a
	 *   handover this node chose, where the remote is still its to write.
	 *   Ignored once {@link #revokeWriting()} said the index was taken away
	 * @return
	 *   {@code false} when the flush of a handover failed and the index was
	 *   left as it is, writer and all, so the caller can call the handover
	 *   off and ask for the flush again later. {@code true} in every other
	 *   case, including a reopen there was nothing to do for
	 */
	public boolean reopen(boolean flushFirst) {
		boolean flush;

		syncLock.writeLock().lock();
		try {
			if(state == IndexState.PULLING) {
				/*
				 * The pull that is running decides how to open the index when
				 * it finishes, and reads the node state at that point.
				 */
				return true;
			}

			if(isClosing()) {
				// An instance that is closed or closing is not brought back
				return true;
			}

			var shouldWrite = !isReadOnly();
			if(isOpenAsHeld(shouldWrite)) {
				/*
				 * Already open the way the node holds it. Skipped rather than
				 * reopened so that an ownership change about other indexes -
				 * or one already applied - does not roll a writer back.
				 *
				 * A handover that was called off leaves a writer that holds
				 * changes the remote does not have. Its flush may have
				 * committed them and failed to push, and the commit manager
				 * gives up its count while the node does not hold the index.
				 * Nothing would push that commit until the next write.
				 */
				if(shouldWrite && state == IndexState.MODIFIED) {
					commitManager.recordUnpushed();
				}

				return true;
			}

			/*
			 * A writer opened over a commit the remote never got - one a close
			 * left behind when its push failed - says it is usable, as it has
			 * changed nothing itself. The copy is asked as well, or the pull
			 * below drops that commit.
			 */
			flush = flushFirst
				&& mayPush()
				&& writer != null
				&& !shouldWrite
				&& (state != IndexState.USABLE || LocalCopy.hasUnpushedChanges(localPath));
		} finally {
			syncLock.writeLock().unlock();
		}

		if(flush) {
			/*
			 * Documents answered but not yet committed would otherwise be
			 * dropped by the pull below - a handover is deliberate, so they
			 * are put where the successor will pull them from.
			 *
			 * An interrupt that reaches a Lucene write is a tragic event, which
			 * closes the writer and drops every change it did not commit. The
			 * flush runs on the executors that Indexes.close shuts down, so the
			 * commit and the push run on a thread that nothing interrupts.
			 */
			try {
				runUninterrupted("index-flush-", () -> {
					commitChanges(PushReason.HANDOVER);
					return null;
				});
			} catch(IOException | RuntimeException e) {
				boolean writerLost;
				syncLock.readLock().lock();
				try {
					writerLost = writer == null;
				} finally {
					syncLock.readLock().unlock();
				}

				if(writerLost) {
					/*
					 * Lucene closed the writer and the flush let it go. The
					 * writer held nothing more that a push could save, so the
					 * handover goes ahead. Calling it off would keep the index
					 * on this node, which can not write it, on every round.
					 */
					logger.atWarn()
						.addKeyValue("index", id)
						.setCause(e)
						.log(
							"The index writer was closed by Lucene when the index was"
								+ " pushed for a handover, handing the index over with"
								+ " what the remote holds; " + e.getMessage()
						);
				} else if(mayPush()) {
					/*
					 * The successor pulls what the remote holds, so pulling
					 * here would drop the documents this instance answered for
					 * and nothing would ever put them anywhere else. The index
					 * is left as it is instead - writer, uncommitted documents
					 * and all - so the caller can call the handover off and
					 * ask for the flush again on a later round.
					 */
					logger.atWarn()
						.addKeyValue("index", id)
						.setCause(e)
						.log(
							"Could not push before handing the index over, keeping"
								+ " the index here; " + e.getMessage()
						);

					return false;
				} else {
					/*
					 * The index was taken away while the flush ran, so a
					 * successor may already write it and nothing here may reach
					 * the remote anymore. What only this instance holds is
					 * given up, which is what the pull below does.
					 */
					logger.atWarn()
						.addKeyValue("index", id)
						.setCause(e)
						.log(
							"The index was taken away while it was being pushed for a"
								+ " handover, giving up its unpushed changes; " + e.getMessage()
						);
				}
			}
		}

		syncLock.writeLock().lock();
		try {
			if(state == IndexState.PULLING || isClosing()) {
				return true;
			}

			if(isOpenAsHeld(!isReadOnly())) {
				/*
				 * Asked again because the lock was let go above. The node can
				 * take the index back in that gap, and a second reopen can open
				 * a writer for it. The pull below releases that writer and
				 * drops every write it answered since.
				 */
				return true;
			}

			state = IndexState.NEEDS_PULL;
		} finally {
			syncLock.writeLock().unlock();
		}

		pull();

		return true;
	}

	/**
	 * Whether this instance is open the way the node holds the index, so that
	 * a reopen has nothing to do. Called with the sync lock held.
	 *
	 * <p>A writer whose claim was revoked is not open the way the node holds
	 * the index, also when the node holds it again. The node can take the
	 * index back before the reopen that the revoke queued has run, and then
	 * the node state and the writer agree again. But that writer may not push,
	 * so each write it acknowledges stays on the local disk only. A reopen
	 * replaces it with a writer on a fresh claim.
	 *
	 * @param shouldWrite
	 *   whether the node holds the index
	 */
	private boolean isOpenAsHeld(boolean shouldWrite) {
		if(state == IndexState.NEEDS_PULL || shouldWrite != (writer != null)) {
			return false;
		}

		return !shouldWrite || mayPush();
	}

	/**
	 * Stop this instance from pushing what it holds, because the node lost the
	 * index without holding it being certain up to now. Another node may
	 * already write it, so everything that is only here is given up rather
	 * than pushed - including a flush that a handover queued moments before.
	 *
	 * <p>Said to the index rather than read from the node state, which the
	 * flush of a handover this node chose reads as not holding the index
	 * either. From here on, a write to this instance is refused as out of
	 * date. Taking the index back is what sets it again: the next reopen opens
	 * a writer on a fresh claim, also when the node already holds the index
	 * again.
	 */
	public void revokeWriting() {
		// Counted first, so that a pull that opens a writer sees the count
		revocations.incrementAndGet();
		this.mayPush = false;
	}

	/**
	 * Count the revocations of the index that the owner of this instance
	 * makes as revocations of this instance.
	 *
	 * <p>The owner revokes the instances it can find, see
	 * {@link #revokeWriting()}. An instance that is still being opened is
	 * not one of them, and a revocation that arrives then does not reach it.
	 * An instance that follows the count of its owner sees such a revocation
	 * anyway: it does not push on a claim that it made before the count
	 * changed. The next reopen claims the writer again.
	 *
	 * <p>Called before the first pull, as the claim of the writer reads the
	 * count.
	 *
	 * @param count
	 *   how many times the owner revoked the index so far; only the changes
	 *   of the value count
	 */
	public void followRevocations(LongSupplier count) {
		this.ownerRevocations = count;
	}

	/**
	 * Get how many revocations this instance has seen, from either
	 * {@link #revokeWriting()} or its owner.
	 */
	private long revocationCount() {
		return revocations.get() + ownerRevocations.getAsLong();
	}

	/**
	 * Get whether what this instance holds may still be pushed, see
	 * {@link #mayPush}. A revocation that did not reach this instance, but
	 * that the count of its owner shows, also clears it.
	 */
	private boolean mayPush() {
		return mayPush && revocationCount() == claimRevocations;
	}

	/**
	 * Remove remote objects that no manifest names anymore, for a generation
	 * that receives no writes and so never pushes.
	 *
	 * <p>Does nothing unless this instance holds the write claim that its
	 * writer opened under, see {@link #revokeWriting()}. A generation opened
	 * read-only, or one whose claim was taken away, may hold a manifest the
	 * remote has moved past.
	 *
	 * <p>Blocks on the remote, see {@link StateSync#sweep()}.
	 *
	 * @throws IOException
	 *   if the remote could not be asked whether the sweep may run
	 */
	public void sweepRemote() throws IOException {
		if(!mayPush()) {
			return;
		}

		sync.sweep();
	}

	/**
	 * Why a push is being made, which is what decides whether the node having
	 * stopped holding the index stops it.
	 */
	private enum PushReason {
		/**
		 * The ordinary work of a node that holds the index.
		 */
		HELD,

		/**
		 * A handover this node chose, or an instance on its way out. The node
		 * has already stopped holding the index by the time such a flush runs
		 * - that order is what keeps a successor from pulling before the flush
		 * lands - so what the index holds is pushed whatever the node state
		 * says now.
		 */
		HANDOVER
	}

	/**
	 * Push what the index holds to the remote.
	 *
	 * @param reason
	 *   why the push is being made, see {@link PushReason}
	 * @throws IndexReadonlyException
	 *   if the node stopped holding the index while the commit ran, where the
	 *   push was the ordinary work of holding it, or if the index was taken
	 *   away from the node rather than handed over - whatever the push is for
	 * @throws IndexOutOfDateException
	 *   if the local copy holds a commit this instance cannot name, which is
	 *   what an index opened read-only holds until the reopen that follows a
	 *   gain opens the writer
	 * @throws SyncConflictException
	 *   if the remote was written by another node
	 * @throws IOException
	 */
	private void sync(PushReason reason) throws IOException {
		var started = System.nanoTime();
		var pushed = false;

		/*
		 * Whether the state was moved to PUSHING, which every way out of this
		 * method has to move it away from again.
		 */
		var tracked = false;

		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				/*
				 * Closed between the commit and this push. There is no snapshot
				 * to read anymore, and pushing without one would replace the
				 * remote manifest with one that lists no files.
				 */
				return;
			}

			/*
			 * Asked again here rather than taken from where the commit started.
			 * A claim that lapses is noticed a round later, and by then the
			 * successor has taken the index over from the manifest the remote
			 * holds - so a push from here can still win the manifest race and
			 * leave the successor giving up documents it has already answered
			 * for. What is here is dropped instead, which the pull that follows
			 * the loss does.
			 */
			if(reason == PushReason.HELD && isReadOnly()) {
				throw new IndexReadonlyException(id);
			}

			/*
			 * A flush for a handover is made after the node stopped holding the
			 * index, so the node state says nothing about whether it may still
			 * be made. What does is the claim this instance opened its writer
			 * under: given up only when the index was taken away rather than
			 * handed over, which is exactly when a successor may already have
			 * written what this push would replace.
			 */
			if(!mayPush()) {
				throw new IndexReadonlyException(id);
			}

			/*
			 * A commit is only there to be named while a writer is open, as the
			 * snapshot policy comes with it. An instance that was opened
			 * read-only would push the definition alone, and the remote would
			 * drop every segment the manifest stops naming - so a directory
			 * holding a commit nothing here can name is left alone for the
			 * reopen that opens the writer. Asked before the state is moved, so
			 * that the refusal leaves the index the way it was found.
			 */
			if(snapshots == null && directory != null && DirectoryReader.indexExists(directory)) {
				throw new IndexOutOfDateException(id, state);
			}

			/*
			 * Saying the index is being pushed for as long as it is keeps a
			 * listing that stops naming the index meanwhile from taking the
			 * local copy with it. Left alone for an index that is not in a
			 * state a push says anything about, so that a pull it is waiting
			 * for is not forgotten.
			 */
			tracked = state.canModifyContents();
			if(tracked) {
				state = IndexState.PUSHING;
			}

			/*
			 * The commit is held for as long as the push runs, so that a merge
			 * finishing in the meantime can not delete a file that is still
			 * being uploaded.
			 */
			var commit = snapshotLatestCommit();
			try {
				sync.push(indexFiles(localPath, commit));
			} finally {
				if(commit != null) {
					snapshots.release(commit);
				}
			}

			if(tracked) {
				synchronized(stateLock) {
					/*
					 * A push carries the commit it started from, so anything
					 * indexed while it ran is still only here - and a
					 * definition can be pushed while documents are waiting for
					 * a commit. Either way the index goes on saying it holds
					 * changes rather than being in step with the remote.
					 */
					if(state == IndexState.PUSHING) {
						state = modifications == committedModifications
							? IndexState.USABLE
							: IndexState.MODIFIED;
					}
				}
			}

			pushed = true;

			var listener = pushListener;
			if(listener != null) {
				sync.syncedVersion().ifPresent(listener::accept);
			}
		} catch(SyncConflictException e) {
			metrics.recordConflict("push");

			logger.atError()
				.addKeyValue("index", id)
				.log("Another node has changed the remote index; " + e.getMessage());

			/*
			 * The remote has moved on without this node, which under a single
			 * indexer means a second writer is running. Nothing was
			 * overwritten and the remote is what to continue from, so local
			 * changes are given up and the next refresh pulls it over.
			 *
			 * Stored under the lock, as a write let through while the push ran
			 * records its change under it as well. Without the lock that record
			 * can land after this one and say the index holds changes, which
			 * nothing pulls.
			 */
			synchronized(stateLock) {
				state = IndexState.NEEDS_PULL;
			}

			throw e;
		} catch(IOException | RuntimeException e) {
			/*
			 * The push did not land, so the index holds changes the remote does
			 * not have - which is what MODIFIED says, whether or not anything
			 * was indexed while the push ran. Left at PUSHING the index would
			 * say a push is running for as long as it is open: the caller
			 * retries the push, but nothing else reads the state as an index
			 * with something to push.
			 *
			 * Stored under the lock and only while the state is still the one
			 * this push set, so that a write recording a change, or a pull
			 * being asked for, is not written over.
			 */
			if(tracked) {
				synchronized(stateLock) {
					if(state == IndexState.PUSHING) {
						state = IndexState.MODIFIED;
					}
				}
			}

			throw e;
		} finally {
			syncLock.readLock().unlock();
			metrics.recordPush(System.nanoTime() - started, pushed);
		}
	}

	/**
	 * Take a snapshot of the newest commit, so that the files it is made up of
	 * stay in place until it is released.
	 *
	 * @return
	 *   the commit, or {@code null} when nothing has been committed yet and
	 *   there is no commit to hold
	 * @throws IOException
	 */
	private IndexCommit snapshotLatestCommit() throws IOException {
		if(snapshots == null || !DirectoryReader.indexExists(directory)) {
			return null;
		}

		return snapshots.snapshot();
	}

	/**
	 * The files that make up the index, being those of a commit together with
	 * the definition that says how to read them. Files Lucene is still writing
	 * belong to a commit that does not exist yet and are left out, as another
	 * node has no use for them.
	 *
	 * <p>A file the engine adds here is rewritten in place, unlike a Lucene
	 * file, and has to be named with the {@code .ef.bin} suffix. The sync
	 * keys such a file by its contents so that a rewrite never replaces the
	 * object an earlier manifest names.
	 *
	 * @param localPath
	 *   directory of the local copy
	 * @param commit
	 *   commit to take the files of, or {@code null} for an index that has not
	 *   been committed yet
	 * @return
	 * @throws IOException
	 */
	private static Set<String> indexFiles(Path localPath, IndexCommit commit) throws IOException {
		var files = new LinkedHashSet<String>();

		if(Files.exists(localPath.resolve(DEFINITION_FILE))) {
			files.add(DEFINITION_FILE);
		}

		/*
		 * Carried whether or not this instance is tracking, so a log written
		 * by an earlier writer survives ownership moving until whoever tracks
		 * resumes or ends it.
		 */
		if(Files.exists(localPath.resolve(CHANGES_FILE))) {
			files.add(CHANGES_FILE);
		}

		if(commit != null) {
			files.addAll(commit.getFileNames());
		}

		return files;
	}

	/**
	 * Push a local copy of a generation that no instance has open. The push
	 * sends what a push of an open instance sends: the files of the newest
	 * commit, the definition, and the change log.
	 *
	 * <p>No Lucene writer holds the directory while this runs, so the caller
	 * must keep every instance of the generation from opening it until this
	 * returns.
	 *
	 * <p>Blocks on the remote, see {@link StateSync#push(Set)}.
	 *
	 * @param localPath
	 *   directory of the local copy
	 * @param sync
	 *   synchronization of the generation, created for this push alone
	 * @throws SyncConflictException
	 *   if another node changed the remote since the copy was synchronized
	 * @throws IOException
	 *   if the copy could not be read or pushed
	 */
	public static void pushLocalCopy(Path localPath, StateSync sync) throws IOException {
		try(var directory = FSDirectory.open(localPath)) {
			var commit = DirectoryReader.indexExists(directory)
				? DirectoryReader.listCommits(directory).getLast()
				: null;

			sync.push(indexFiles(localPath, commit));
		}
	}

	/**
	 * Get the current state of the index.
	 *
	 * @return
	 */
	public IndexState getState() {
		syncLock.readLock().lock();
		try {
			return state;
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Whether this instance is closed or being closed. Read where something is
	 * about to be pulled or opened: the local directory belongs to the next
	 * instance from the moment a close starts, and the state only says CLOSED
	 * at the end of that close.
	 *
	 * <p>Call with a side of {@link #syncLock} held.
	 */
	private boolean isClosing() {
		return closing || state == IndexState.CLOSED;
	}

	/**
	 * Get how many changed documents are waiting for a commit. Always zero on
	 * a node that does not write the index.
	 *
	 * @return
	 */
	public long getPendingChanges() {
		return commitManager.pendingChanges();
	}

	/**
	 * Get how long the oldest change waiting for a commit has waited. This is
	 * how far behind a search on another node can be, since nothing reaches a
	 * reader before it is committed.
	 *
	 * @return
	 *   {@link Duration#ZERO} when nothing is waiting
	 */
	public Duration getPendingAge() {
		return commitManager.getPendingAge();
	}

	/**
	 * Get whether the Lucene writer holds anything its last commit did not
	 * take. Merges finishing in the background put the writer in this state
	 * without any document changing, and only a commit takes it out again.
	 *
	 * @return
	 *   {@code false} on a node that does not write the index
	 */
	public boolean hasUncommittedLuceneChanges() {
		syncLock.readLock().lock();
		try {
			return writer != null && writer.hasUncommittedChanges();
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Get whether Lucene is merging segments of this index or holds merges
	 * waiting to run. A merge that finishes leaves the writer with
	 * {@link #hasUncommittedLuceneChanges() uncommitted changes}.
	 *
	 * @return
	 *   {@code false} on a node that does not write the index
	 */
	public boolean hasPendingMerges() {
		syncLock.readLock().lock();
		try {
			return writer != null && writer.hasPendingMerges();
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Work out which Lucene version created this index and what that means for
	 * how much longer it can be read, saying so when the answer has changed.
	 *
	 * Called while the write lock is held, from the part of a pull that has the
	 * local files in place but has not opened them yet.
	 *
	 * @return
	 */
	private LuceneCompatibility refreshLuceneCompatibility() {
		/*
		 * What the synchronization recorded is preferred, as it is the answer
		 * for the index rather than for the copy that happens to be on this
		 * disk. Reading the segments is what covers an index synchronized
		 * before the version was recorded, and one that is not synchronized at
		 * all.
		 */
		var createdMajor = sync.luceneCreatedMajor();
		if(createdMajor.isEmpty()) {
			createdMajor = readLuceneCreatedMajor();
		}

		this.luceneCreatedMajor = createdMajor;

		var compatibility = LuceneCompatibility.of(createdMajor);
		if(compatibility == reportedCompatibility) {
			return compatibility;
		}

		this.reportedCompatibility = compatibility;

		if(compatibility == LuceneCompatibility.ENDING) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("luceneCreatedMajor", createdMajor.getAsInt())
				.log(
					"Index was created with Lucene " + createdMajor.getAsInt()
						+ ".x, the oldest this build reads. Reindex it before"
						+ " upgrading this node across a Lucene major"
				);
		} else if(compatibility == LuceneCompatibility.UNREADABLE) {
			logger.atError()
				.addKeyValue("index", id)
				.addKeyValue("luceneCreatedMajor", createdMajor.getAsInt())
				.log(
					"Index was created with Lucene " + createdMajor.getAsInt()
						+ ".x, which this build can no longer read. Reindex the"
						+ " documents into a new index to recover them"
				);
		}

		return compatibility;
	}

	/**
	 * Read which major Lucene version created the local files, or empty when
	 * there is no commit to read it from or it could not be read.
	 *
	 * @return
	 */
	private OptionalInt readLuceneCreatedMajor() {
		try {
			/*
			 * Read without a minimum supported version, so that an index too
			 * old to open still answers which version made it - refusing is
			 * what the answer is for.
			 */
			return OptionalInt.of(
				SegmentInfos.readLatestCommit(directory, 0).getIndexCreatedVersionMajor()
			);
		} catch(IndexNotFoundException e) {
			// Nothing has been committed yet, so no version has been decided
			return OptionalInt.empty();
		} catch(IOException e) {
			logger.atWarn()
				.addKeyValue("index", id)
				.setCause(e)
				.log("Could not read which Lucene version created the index; " + e.getMessage());

			return OptionalInt.empty();
		}
	}

	/**
	 * Get how much longer the Lucene files of this index can be read.
	 *
	 * The version an index was created with never changes, but what reads it
	 * does - an index that is {@link LuceneCompatibility#ENDING} has to be
	 * reindexed before this node is upgraded across a Lucene major, or it
	 * becomes unreadable.
	 *
	 * @return
	 */
	public LuceneCompatibility getLuceneCompatibility() {
		return LuceneCompatibility.of(luceneCreatedMajor);
	}

	/**
	 * Get the major Lucene version this index was created with, or empty when
	 * nothing recorded one and there is no commit to read it from.
	 *
	 * @return
	 */
	public OptionalInt getLuceneCreatedMajor() {
		return luceneCreatedMajor;
	}

	/**
	 * Whether the newest commit in the local copy holds documents. Opens the
	 * directory if it is not open yet. Called with the write lock held.
	 */
	private boolean holdsCommittedDocuments() throws IOException {
		if(this.directory == null) {
			this.directory = FSDirectory.open(localPath);
		}

		return DirectoryReader.indexExists(directory)
			&& SegmentInfos.readLatestCommit(directory).totalMaxDoc() > 0;
	}

	private IndexDef readDefinition() {
		try(var in = Files.newInputStream(localPath.resolve(DEFINITION_FILE))) {
			return IndexDef.parseFrom(in);
		} catch(NoSuchFileException e) {
			// The index is new and has no definition
			return IndexDef.getDefaultInstance();
		} catch(IOException e) {
			logger.atError()
				.addKeyValue("index", id)
				.setCause(e)
				.log("Failed to read index definition; " + e.getMessage());
			return null;
		}
	}

	/**
	 * Get the current definition of the index.
	 *
	 * @return
	 */
	public IndexDef getDefinition() {
		syncLock.readLock().lock();
		try {
			return definition;
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Get the version of the current definition. The version is derived from
	 * the contents of the definition, so two indexes with the same definition
	 * have the same version.
	 *
	 * Used to detect concurrent modifications, see
	 * {@link #updateDefinition(IndexDef, String)}.
	 *
	 * @return
	 */
	public String getDefinitionVersion() {
		syncLock.readLock().lock();
		try {
			return definitionVersion;
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Update the definition of the index.
	 *
	 * @param def
	 * @throws IndexDefinitionIncompatibleException
	 *   if the index holds documents that were not indexed under {@code def}
	 * @throws IOException
	 */
	public void updateDefinition(IndexDef def) throws IOException {
		updateDefinition(def, null, false);
	}

	/**
	 * Update the definition of the index, optionally only if the current
	 * definition has the expected version.
	 *
	 * @param def
	 * @param expectedVersion
	 *   version the current definition is expected to have, or {@code null} to
	 *   update no matter the current version
	 * @throws IndexDefinitionIncompatibleException
	 *   if the index holds documents that were not indexed under {@code def}
	 * @throws IOException
	 */
	public void updateDefinition(IndexDef def, String expectedVersion) throws IOException {
		updateDefinition(def, expectedVersion, false);
	}

	/**
	 * Update the definition of the index, optionally only if the current
	 * definition has the expected version. The check and the update are
	 * performed atomically, so a caller that read a definition and its version
	 * can update it without racing another caller.
	 *
	 * <p>A definition that reaches nothing already indexed is refused while the
	 * index holds documents, which is what keeps a definition and the documents
	 * under it saying the same thing. Which differences those are, and why the
	 * alternative is a search quietly answering with less than it should, is in
	 * {@link DefinitionCompatibility}; the way through is a new generation. The
	 * count is read here rather than by the caller because the write lock is
	 * what makes it and the definition one answer - a document indexed between
	 * the two would be indexed under a definition that was about to be replaced.
	 *
	 * @param def
	 * @param expectedVersion
	 *   version the current definition is expected to have, or {@code null} to
	 *   update no matter the current version
	 * @param allowStaleDocuments
	 *   {@code true} to store the definition even where the documents already
	 *   indexed were not indexed under it, leaving them answering as they were
	 *   until they are indexed again
	 * @throws IndexDefinitionIncompatibleException
	 *   if the index holds documents that were not indexed under {@code def}
	 *   and {@code allowStaleDocuments} is {@code false}, or if {@code def}
	 *   gives a field Lucene has written another shape - see
	 *   {@link DefinitionCompatibility#reshapingWritten}
	 * @throws IndexOutOfDateException
	 *   if the index cannot be written right now, see {@link #checkModifiable()}
	 * @throws IOException
	 */
	public void updateDefinition(
		IndexDef def,
		String expectedVersion,
		boolean allowStaleDocuments
	) throws IOException {
		syncLock.writeLock().lock();
		try {
			/*
			 * The definition is pushed with the files of the newest commit, so
			 * this is a write like any other: it goes through the same rules,
			 * including the one that refuses an index whose writer the reopen
			 * after a gain has not opened yet. Without it the push would name
			 * the definition and no Lucene file, and the remote would keep only
			 * that.
			 */
			checkModifiable();

			if(expectedVersion != null && !expectedVersion.equals(definitionVersion)) {
				throw new IndexVersionMismatchException(id, expectedVersion, definitionVersion);
			}

			/*
			 * Without documents, or when the caller accepts stale ones, only
			 * what Lucene itself refuses is left to refuse: a field it has
			 * written keeps its shape, also after every document holding it
			 * was removed.
			 */
			var differences = DefinitionCompatibility.check(this.definition, def);
			var refused = !allowStaleDocuments && holdsDocuments()
				? differences
				: DefinitionCompatibility.reshapingWritten(differences, writtenFields());
			if(!refused.isEmpty()) {
				throw new IndexDefinitionIncompatibleException(refused);
			}

			/*
			 * The highlight layout is the index's to keep rather than the
			 * caller's to send, so it is carried over from the definition being
			 * replaced - see IndexSchema.resolveHighlightLayout.
			 */
			var layout = IndexSchema.resolveHighlightLayout(def, this.definition);
			if(layout != IndexDef.HighlightLayout.HIGHLIGHT_LAYOUT_UNSPECIFIED) {
				def = def.toBuilder().setHighlightLayout(layout).build();
			}

			/*
			 * Record what the definition needs, so that a node without one of
			 * those features can tell rather than indexing without it.
			 */
			var described = IndexFeatures.describe(withDefaults(def));

			/*
			 * The schema is checked before the file is written, and used only
			 * after the write succeeds. Searches read the schema without a
			 * lock. If the schema changed first and the write then failed,
			 * documents would be indexed under a definition that a restart or
			 * a pull does not read back.
			 */
			var prepared = schema.prepare(described);

			DurableFiles.replace(
				localPath.resolve(DEFINITION_FILE),
				described.toByteArray()
			);

			schema.apply(prepared);
			this.definition = described;
			this.definitionVersion = version(described);
			sync(PushReason.HELD);
		} finally {
			syncLock.writeLock().unlock();
		}
	}

	/**
	 * Get whether anything is indexed here that a definition change could
	 * leave behind.
	 *
	 * Counted from the writer rather than from a searcher, so a document
	 * indexed but not committed yet counts - it was written under the
	 * definition that is about to be replaced the same way a committed one was.
	 * Child documents count too: a value written as its own unit is as much a
	 * thing that was analyzed as the document holding it.
	 *
	 * Only called with the write lock held, which is what keeps the answer true
	 * for as long as it is acted on.
	 *
	 * @return
	 */
	private boolean holdsDocuments() {
		/*
		 * A writable index has a writer from the moment it is pulled, so a null
		 * one here is an index nothing has been written to.
		 */
		return writer != null && writer.getDocStats().numDocs > 0;
	}

	/**
	 * Get the fields the writer has written, by the name a document gives
	 * them. The writer keeps a field after every document holding it was
	 * removed, so this is what Lucene holds the shape of.
	 *
	 * Only called with the write lock held.
	 */
	private SetIterable<String> writtenFields() {
		if(writer == null) {
			return Sets.immutable.empty();
		}

		var result = Sets.mutable.<String>empty();
		for(var name : writer.getFieldNames()) {
			var parsed = FieldNames.parse(name);
			if(parsed != null) {
				result.add(parsed.field());
			}
		}

		return result;
	}

	/**
	 * Fill in the parts of a definition the caller left to the engine.
	 *
	 * Most defaults stay unset, so that what they mean is decided when they are
	 * read and one of them can be reconsidered later. This one is written out
	 * instead, because it decides what goes on disk for every document indexed
	 * from here on - an index that was created keeping its documents should go
	 * on keeping them, whatever a later version would have chosen for a new
	 * one.
	 *
	 * @param def
	 * @return
	 */
	private static IndexDef withDefaults(IndexDef def) {
		if(def.hasSource()) {
			return def;
		}

		return def.toBuilder()
			.setSource(IndexDef.SourceMode.SOURCE_MODE_FULL)
			.build();
	}

	/**
	 * Calculate the version of a definition. Uses deterministic serialization
	 * so that the map of fields does not affect the result.
	 *
	 * @param def
	 * @return
	 */
	private static String version(IndexDef def) {
		try {
			var bytes = new ByteArrayOutputStream();
			var out = CodedOutputStream.newInstance(bytes);
			out.useDeterministicSerialization();
			def.writeTo(out);
			out.flush();

			var digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
			return HexFormat.of().formatHex(digest, 0, 16);
		} catch(IOException | NoSuchAlgorithmException e) {
			throw new IllegalStateException("Unable to calculate version of definition", e);
		}
	}

	/**
	 * Get the fields available in this index.
	 *
	 * @return
	 */
	public ImmutableList<Field> getFields() {
		return schema.getFields();
	}

	/**
	 * Get a field of this index by the name a value would be given to,
	 * resolving the wildcard patterns the definition declares.
	 *
	 * @param name
	 * @return
	 *   the field, or empty when the definition has nothing that name belongs
	 *   to
	 */
	public Optional<Field> getField(String name) {
		return schema.getField(name);
	}

	/**
	 * Get a field inside an object field, by the dotted path through it - the
	 * field {@code price} inside the object {@code variants} is
	 * {@code variants.price}. Fields at the root are found through
	 * {@link #getField(String)}, never here.
	 *
	 * @param path
	 * @return
	 *   the field, or empty when no object of the definition holds that path
	 */
	public Optional<IndexSchema.NestedField> getNestedField(String path) {
		return schema.getNestedField(path);
	}

	/**
	 * Refuse a change to the contents of this index that can not be made right
	 * now. Called while holding the lock the change is made under, as the
	 * answer only holds for as long as it is held.
	 *
	 * @throws IndexClosedException
	 *   if this instance is closed or being closed
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IndexOutOfDateException
	 *   if the index is being synchronized, where writing would leave the local
	 *   copy and the remote disagreeing about what the index holds, or if
	 *   Lucene closed the writer and the next pull has not opened a new one
	 */
	private void checkModifiable() {
		if(isClosing()) {
			/*
			 * Refused from the start of a close, not only from its end. The
			 * close commits and pushes once, and a write accepted after that
			 * commit is only in the commit Lucene makes as the writer closes.
			 * That local commit is never pushed: the next instance opens it as
			 * its baseline and counts no change in it.
			 */
			throw new IndexClosedException(id);
		}

		if(isReadOnly()) {
			throw new IndexReadonlyException(id);
		}

		if(!state.canModifyContents()) {
			throw new IndexOutOfDateException(id, state);
		}

		if(writer == null) {
			/*
			 * The node may write the index but the directory is still open the
			 * read-only way - the node took the index moments ago and the
			 * reopen has not finished. Refused as out of date so the caller
			 * retries, rather than reaching the writer that is not there.
			 */
			throw new IndexOutOfDateException(id, state);
		}

		if(isLost(writer)) {
			/*
			 * Lucene closed the writer after a failed flush or merge. Refused
			 * as out of date so the caller retries on the writer that the next
			 * pull opens.
			 */
			queueLostWriterDrop();
			throw new IndexOutOfDateException(id, state);
		}

		if(!mayPush()) {
			/*
			 * The claim of this writer was revoked, and the node took the
			 * index back before the reopen that replaces the writer has run.
			 * This writer may never push, so a write it acknowledges is lost.
			 * Refused as out of date so the caller retries on the new writer.
			 */
			throw new IndexOutOfDateException(id, state);
		}
	}

	/**
	 * Record that the contents of the index have changed: the index holds
	 * something the remote does not until the next push, the change counts
	 * towards the next commit this index makes on its own, and towards the
	 * write load the node sheds indexes by.
	 *
	 * <p>An index that has to be pulled goes on having to be pulled. The
	 * change is counted the same way, as the writer really does hold it until
	 * the pull rolls it back.
	 *
	 * @param changes
	 *   how many documents the change covered
	 */
	private void markModified(long changes) {
		synchronized(stateLock) {
			modifications += changes;

			/*
			 * A push that conflicted while this change was being made gave the
			 * local copy up for the remote. Saying the index holds changes
			 * would keep the refresh from pulling it, and every commit after
			 * this one would conflict anew while the writes it took are
			 * dropped by the pull that ends it.
			 */
			if(state != IndexState.NEEDS_PULL) {
				state = IndexState.MODIFIED;
			}
		}

		commitManager.recordChange(changes);
		nodeState.recordWrite(indexName, changes);
	}

	/**
	 * Add a document to the index.
	 *
	 * @param doc
	 * @throws IOException
	 */
	public void addDocument(Document doc) throws IOException {
		addDocument(doc, Sets.immutable.empty());
	}

	/**
	 * Add a document that replaces in full what the index holds under its
	 * key, signal fields included.
	 *
	 * <p>{@link #addDocument(Document)} keeps the value the index holds for a
	 * signal field the document does not give. This method empties it. Use it
	 * when the document is a copy of what another index holds, such as a copy
	 * into the target of a reindex, so that a signal emptied in the other
	 * index is empty here too.
	 *
	 * @param doc
	 * @throws IOException
	 */
	public void replaceDocument(Document doc) throws IOException {
		addDocument(
			doc,
			schema.getSignalFields().collect(Field::getName).toSet()
		);
	}

	/**
	 * Add a document to the index, with the signal fields it states exactly.
	 *
	 * @param doc
	 * @param statedSignals
	 *   the signal fields the document states exactly. One of them that the
	 *   document gives no value is emptied, instead of keeping the value the
	 *   index holds for it
	 * @throws IOException
	 */
	private void addDocument(Document doc, SetIterable<String> statedSignals) throws IOException {
		writeGate.readLock().lock();
		syncLock.readLock().lock();
		try {
			checkModifiable();

			var luceneDoc = new org.apache.lucene.document.Document();

			var errors = Lists.mutable.<ErrorMessage>empty();
			var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());

			// Keep track of fields found so that all required fields are present
			var fieldsFound = Sets.mutable.<String>empty();

			/*
			 * Which field every value so far was given to, counted per locale:
			 * a locale specific field holds one variant per locale, so a value
			 * per translation is one value each rather than several. Counted
			 * under the name the value arrived with, so the concrete fields a
			 * wildcard pattern stands for are each their own count.
			 */
			var valuesSeen = Sets.mutable.<Pair<String, String>>empty();
			Term primaryKeyTerm = null;

			/*
			 * The values given to locale specific fields, kept per locale so
			 * that the locales the document left empty can be filled from the
			 * ones it did give - which is only known once every value has been
			 * seen. Left null when the index fills nothing, so a document
			 * costs nothing for a feature the index does not use.
			 */
			var localized = schema.hasLocaleFallback()
				? Maps.mutable.<String, LocalizedValues>empty()
				: null;

			/*
			 * The values of nested object fields become Lucene documents of
			 * their own, collected here and written in one block with the
			 * document at the end - which is what lets a search ask about one
			 * value at a time. Flattened objects write into the document
			 * itself and never land here.
			 */
			var childDocs = Lists.mutable.<org.apache.lucene.document.Document>empty();
			var childCounts = Maps.mutable.<String, Integer>empty();

			/*
			 * What every value of a keyed object field read for its key, so a
			 * document giving two values the same one is refused. Nothing else
			 * checks, and every place that names a value by its key relies on
			 * the name reaching one value.
			 */
			var keysSeen = Sets.mutable.<Pair<String, String>>empty();

			for(Document.Value value : doc.fields()) {
				var field = schema.getField(value.name());
				if(field.isEmpty()) {
					errors.add(
						ERROR_FIELD_NOT_FOUND.toMessage(
							ObjectLocation.root().forField(value.name()),
							"name",
							value.name()
						)
					);
					continue;
				}

				/*
				 * A flattened path resolves to a field, but a document gives
				 * its value inside the object - refused so there is one way to
				 * write a thing, and so the counting of values per field never
				 * has to reconcile two spellings of the same one.
				 */
				var enclosingObject = schema.getFlattenedObjectOf(value.name());
				if(enclosingObject.isPresent()) {
					errors.add(
						ERROR_FIELD_INSIDE_OBJECT.toMessage(
							ObjectLocation.root().forField(value.name()),
							"name", value.name(),
							"path", enclosingObject.get()
						)
					);
					continue;
				}

				var field0 = field.get();
				var type = field0.getType();

				if(field0.isObject()) {
					if(value.locale() != null) {
						errors.add(
							ERROR_LOCALE_NOT_ALLOWED.toMessage(
								ObjectLocation.root().forField(value.name()),
								"name", value.name(),
								"locale", value.locale()
							)
						);
						continue;
					}

					if(!valuesSeen.add(Tuples.pair(value.name(), (String) null))
						&& !field0.isMultiple()) {
						errors.add(
							ERROR_NOT_MULTIPLE.toMessage(
								ObjectLocation.root().forField(value.name()),
								"name", value.name()
							)
						);
						continue;
					}

					var position = childCounts.merge(value.name(), 1, Integer::sum) - 1;

					if(!(value.value() instanceof Document subDocument)) {
						errors.add(
							ERROR_NOT_A_DOCUMENT.toMessage(
								ObjectLocation.root().forField(value.name()).forIndex(position),
								"name", value.name()
							)
						);
						continue;
					}

					if(duplicateObjectKey(
						value.name(), value.name(), field0, subDocument,
						ObjectLocation.root().forField(value.name()).forIndex(position),
						keysSeen, errors
					)) {
						continue;
					}

					if(field0.isNestedObject()) {
						childDocs.add(
							childDocument(
								field0,
								value.name(),
								subDocument,
								ObjectLocation.root().forField(value.name()).forIndex(position),
								encounter,
								childDocs,
								keysSeen,
								errors
							)
						);
					} else {
						indexObjectValue(
							field0,
							value.name(),
							subDocument,
							ObjectLocation.root().forField(value.name()).forIndex(position),
							encounter,
							luceneDoc,
							childDocs,
							null,
							keysSeen,
							errors
						);
					}

					fieldsFound.add(value.name());
					continue;
				}

				if(value.value() instanceof Document) {
					errors.add(
						ERROR_UNEXPECTED_DOCUMENT.toMessage(
							ObjectLocation.root().forField(value.name()),
							"name", value.name()
						)
					);
					continue;
				}

				/*
				 * Analysis and collation follow the locale of each value, so it
				 * is resolved per value rather than per document. A field that
				 * is not locale specific holds one variant, so a value carrying
				 * a locale there says something the field can not keep; one
				 * that is refuses locales it never declared, because indexing
				 * them would write variants nothing ever searches.
				 */
				String tag = null;
				if(field0.isLocaleSpecific()) {
					if(value.locale() == null) {
						tag = field0.getDefaultLocale();
					} else {
						/*
						 * Matched as closely as the declared locales tell
						 * apart rather than exactly, so a value arriving as
						 * `nb-NO` lands in the `no` variant of a field that
						 * holds Norwegian as one language.
						 */
						var resolved = field0.resolveLocale(value.locale());
						if(resolved.isEmpty()) {
							errors.add(
								ERROR_LOCALE_NOT_DECLARED.toMessage(
									ObjectLocation.root().forField(value.name()),
									"name", value.name(),
									"locale", value.locale()
								)
							);
							continue;
						}

						tag = resolved.get();
					}

					// Declared locales are validated with the definition
					encounter.updateLocale(Locales.get(tag).orElseThrow());
				} else {
					if(value.locale() != null) {
						errors.add(
							ERROR_LOCALE_NOT_ALLOWED.toMessage(
								ObjectLocation.root().forField(value.name()),
								"name", value.name(),
								"locale", value.locale()
							)
						);
						continue;
					}

					encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
				}

				/*
				 * The second value for a field - for a locale specific one, the
				 * second in the same locale - is refused unless the field is
				 * declared multiple.
				 */
				if(!valuesSeen.add(Tuples.pair(value.name(), tag)) && !field0.isMultiple()) {
					errors.add(
						tag == null
							? ERROR_NOT_MULTIPLE.toMessage(
								ObjectLocation.root().forField(value.name()),
								"name", value.name()
							)
							: ERROR_NOT_MULTIPLE_IN_LOCALE.toMessage(
								ObjectLocation.root().forField(value.name()),
								"name", value.name(),
								"locale", tag
							)
					);
					continue;
				}

				encounter.updateValue(value.name(), field0.getDef());

				try {
					for(var indexableField : type.createFields(encounter, value.value())) {
						luceneDoc.add(indexableField);
					}
				} catch(ValidationException e) {
					/*
					 * A value the type refuses joins the other problems of the
					 * document, so everything wrong with it is reported at once.
					 * The field was given, so it is not also reported as missing.
					 */
					errors.addAllIterable(e.getErrors());
					fieldsFound.add(value.name());
					continue;
				}

				/*
				 * Built once the type has accepted the value, so a key of the
				 * wrong type is refused as a mistake in the document.
				 */
				if(field0.getDef().getPrimaryKey()) {
					primaryKeyTerm = type.createPrimaryKeyTerm(encounter, value.value());
				}

				if(localized != null && tag != null) {
					localized
						.getIfAbsentPut(
							value.name(),
							() -> new LocalizedValues(field0, Maps.mutable.empty())
						)
						.byLocale()
						.getIfAbsentPut(tag, Lists.mutable::empty)
						.add(value.value());
				}

				fieldsFound.add(value.name());
			}

			/*
			 * Only worth doing for a document the index is going to accept -
			 * one already being refused would write copies nothing keeps.
			 */
			if(localized != null && errors.isEmpty()) {
				fillMissingLocales(localized, encounter, luceneDoc, errors);
			}

			for(var field : schema.getRequiredFields()) {
				if(!fieldsFound.contains(field)) {
					errors.add(
						ERROR_REQUIRED_FIELD_MISSING.toMessage(
							ObjectLocation.root().forField(field),
							"name",
							field
						)
					);
				}
			}

			if(!errors.isEmpty()) {
				throw new ValidationException(errors);
			}

			/*
			 * Written after the fields have been checked, so that the copy kept
			 * is one the definition accepted rather than whatever arrived.
			 */
			byte[] source = null;
			if(schema.isSourceStored()) {
				/*
				 * The signal fields are left out of the copy: their values are
				 * refreshed in place, and a copy would go on answering with
				 * what the document was first given. See SignalValues.
				 */
				source = DocumentSource.encode(doc, SignalValues.keptInSource(schema));
				luceneDoc.add(new StoredField(FieldNames.SOURCE, source));
			}

			/*
			 * Every Lucene document of a segment has to hold every analyzed
			 * field for Lucene to store the norms densely, so the document and
			 * the values of its object fields are filled out here, once the
			 * fields they do hold are known. See AnalyzedFields.
			 */
			var analyzedFields = schema.getAnalyzedFields();
			analyzedFields.padTo(luceneDoc);
			for(var child : childDocs) {
				analyzedFields.padTo(child);
			}

			/*
			 * Held from here until the document has been written and remembered,
			 * so that a partial update of the same document can not read what
			 * was there before this and write its merge over the top.
			 */
			var documentLock = primaryKeyTerm == null ? null : lockFor(primaryKeyTerm.bytes());
			if(documentLock != null) {
				documentLock.lock();
			}

			try {
				/*
				 * A signal field the document did not give keeps the value the
				 * index holds for it: the value belongs to whatever refreshes
				 * it, and a catalogue reload that never mentions it must not
				 * wipe what the last refresh wrote. A field the caller states
				 * exactly is not carried over. Read under the lock, so a
				 * refresh cannot slip in between the read and the write.
				 */
				MutableMap<String, Object> signalValues = null;
				if(schema.hasSignalFields()) {
					signalValues = carrySignalsOver(luceneDoc, encounter, primaryKeyTerm, statedSignals);
				}

				if(childDocs.isEmpty()) {
					if(primaryKeyTerm != null) {
						writer.updateDocument(primaryKeyTerm, luceneDoc);
					} else {
						writer.addDocument(luceneDoc);
					}
				} else {
					/*
					 * The document and the values of its object fields are
					 * written as one block, values first - which is the order
					 * joining them back together relies on. Every value carries
					 * the primary key of its document, so replacing the document
					 * by key replaces the whole block; a value left behind would
					 * go on answering `nested` clauses for a document that no
					 * longer says it.
					 */
					if(primaryKeyTerm != null) {
						for(var child : childDocs) {
							child.add(
								new org.apache.lucene.document.StringField(
									primaryKeyTerm.field(),
									primaryKeyTerm.bytes(),
									org.apache.lucene.document.Field.Store.NO
								)
							);
						}
					}

					var block = childDocs.with(luceneDoc);
					if(primaryKeyTerm != null) {
						writer.updateDocuments(primaryKeyTerm, block);
					} else {
						writer.addDocuments(block);
					}
				}

				if(primaryKeyTerm != null) {
					if(source != null) {
						rememberSource(primaryKeyTerm.bytes(), source);
					} else if(signalValues != null) {
						/*
						 * Without a copy there is nothing to remember but that
						 * the document is there, which is what a refresh of its
						 * signal fields asks before the reader knows of it.
						 */
						rememberSource(primaryKeyTerm.bytes(), PRESENT);
					}

					if(signalValues != null) {
						rememberSignals(primaryKeyTerm.bytes(), signalValues);
					}
				}
			} finally {
				if(documentLock != null) {
					documentLock.unlock();
				}
			}

			var log = this.changeLog;
			if(log != null && primaryKeyTerm != null) {
				log.record(primaryKeyTerm.bytes());
			}

			markModified(1);
		} finally {
			syncLock.readLock().unlock();
			writeGate.readLock().unlock();
		}
	}

	/**
	 * Give a document being written the values of the signal fields it did
	 * not give, from what the index holds for its key, and say what every
	 * signal field of it holds once written.
	 *
	 * @param luceneDoc
	 *   the Lucene document built from it, which the carried values are added
	 *   to
	 * @param encounter
	 *   the encounter the fields were built with
	 * @param primaryKeyTerm
	 *   the key of the document, or {@code null} when the index declares no
	 *   primary key - then nothing can be carried over, as nothing names what
	 *   the document replaces
	 * @param statedSignals
	 *   the signal fields the document states exactly, which are never carried
	 *   over. One the document gives no value holds nothing once written
	 * @return
	 *   what each signal field holds, by name, {@code null} for one holding
	 *   nothing
	 * @throws IOException
	 */
	private MutableMap<String, Object> carrySignalsOver(
		org.apache.lucene.document.Document luceneDoc,
		IndexEncounterImpl encounter,
		Term primaryKeyTerm,
		SetIterable<String> statedSignals
	) throws IOException {
		var values = Maps.mutable.<String, Object>empty();
		MutableList<Field> missing = null;

		for(var field : schema.getSignalFields()) {
			var name = field.getName();
			var written = luceneDoc.getField(FieldNames.name(name, null, FieldNames.SORT));
			if(written != null) {
				values.put(name, field.getType().readSignalValue(written.numericValue().longValue()));
				continue;
			}

			if(statedSignals.contains(name)) {
				values.put(name, null);
				continue;
			}

			if(missing == null) {
				missing = Lists.mutable.empty();
			}
			missing.add(field);
		}

		if(missing == null || primaryKeyTerm == null) {
			if(missing != null) {
				missing.forEach(field -> values.put(field.getName(), null));
			}

			return values;
		}

		var current = currentSignals(primaryKeyTerm);
		for(var field : missing) {
			var name = field.getName();
			var value = current == null ? null : current.get(name);
			values.put(name, value);

			if(value != null) {
				encounter.updateValue(name, field.getDef());
				luceneDoc.add(field.getType().createSignalField(encounter, value));
			}
		}

		return values;
	}

	/**
	 * What a document gave one locale specific field, kept per locale so the
	 * locales it left empty can be filled from the ones it did give.
	 *
	 * @param field
	 *   the field the values were given to. Kept alongside because a value
	 *   arrives under a concrete name while the field may be a pattern several
	 *   names resolve to
	 * @param byLocale
	 *   the values, keyed by the declared locale they resolved to
	 */
	private record LocalizedValues(
		Field field,
		MutableMap<String, MutableList<Object>> byLocale
	) {
	}

	/**
	 * Write the variants of a document that its values left empty, taking each
	 * from the first locale of the index's chain the document did give.
	 *
	 * The value is written as the locale it fills rather than as the one it
	 * came from: analysis has to answer the terms a search of that variant
	 * produces, and a collation key is only comparable with the others in its
	 * variant when the same collator made them. What the document says is
	 * untouched - the copies live in the Lucene fields alone, and results are
	 * read from the document as it was given.
	 *
	 * @param localized
	 *   what the document gave each locale specific field
	 * @param encounter
	 * @param luceneDoc
	 *   the document being built, which the copies are added to
	 * @param errors
	 *   where problems with a copy are collected
	 */
	private void fillMissingLocales(
		MapIterable<String, LocalizedValues> localized,
		IndexEncounterImpl encounter,
		org.apache.lucene.document.Document luceneDoc,
		MutableList<ErrorMessage> errors
	) {
		for(var entry : localized.keyValuesView()) {
			var name = entry.getOne();
			var field = entry.getTwo().field();
			var byLocale = entry.getTwo().byLocale();

			// Empty for a field the index or the field itself leaves alone
			var chain = schema.getLocaleFallbackChain(field);
			if(chain.isEmpty()) {
				continue;
			}

			for(var locale : field.getLocales()) {
				if(byLocale.containsKey(locale)) {
					// The document said this locale itself
					continue;
				}

				/*
				 * The first locale of the chain the document gave. A chain
				 * naming locales this document holds none of leaves the
				 * variant empty, the way it was before there was a chain.
				 */
				var source = chain.detect(byLocale::containsKey);
				if(source == null) {
					continue;
				}

				encounter.updateLocale(Locales.get(locale).orElseThrow());
				encounter.updateValue(name, field.getDef());

				try {
					for(var value : byLocale.get(source)) {
						for(var indexableField : field.getType().createFields(encounter, value)) {
							luceneDoc.add(indexableField);
						}
					}
				} catch(ValidationException e) {
					errors.addAllIterable(e.getErrors());
				}
			}
		}
	}

	/**
	 * Turn one value of a nested object field into the Lucene document it is
	 * indexed as.
	 *
	 * <p>Everything is written under the name the document gave the object.
	 * That is the definition's own name for it unless the name is a pattern.
	 * A {@code nested} clause is scoped by the mark on the value, so writing
	 * the pattern would put the values of every name it matched in one place.
	 *
	 * @param objectField
	 *   the object field the value was given to
	 * @param objectName
	 *   the name the document gave it under
	 * @param value
	 *   the value, a document of its own
	 * @param location
	 *   where the value sits in the document, used to point at errors
	 * @param encounter
	 * @param childDocs
	 *   where the values of nested object fields land as documents
	 * @param keysSeen
	 *   what every value of a keyed object field read for its key, shared
	 *   across the whole document
	 * @param errors
	 *   where problems with the value are collected
	 * @return
	 */
	private org.apache.lucene.document.Document childDocument(
		Field objectField,
		String objectName,
		Document value,
		ObjectLocation location,
		IndexEncounterImpl encounter,
		MutableList<org.apache.lucene.document.Document> childDocs,
		MutableSet<Pair<String, String>> keysSeen,
		MutableList<ErrorMessage> errors
	) {
		var child = new org.apache.lucene.document.Document();
		NestedDocuments.mark(child, objectName);

		indexObjectValue(
			objectField, objectName, value, location, encounter,
			child, childDocs, objectName, keysSeen, errors
		);

		return child;
	}

	/**
	 * Index one value of an object field into the document that holds its
	 * fields, checking them the way {@link #addDocument} checks the document's
	 * own. For a flattened object that document is the one the value arrived
	 * in; for a nested object it is the value's own, built by
	 * {@link #childDocument}. Objects nest, so this recurses: a single or
	 * flattened object inside folds into the same target, and a nested list
	 * inside starts a document of its own.
	 *
	 * The names inside the value are the ones the object declares; what they
	 * are written under is the dotted path through the object, so a search
	 * finds them by the name it knows. A field allowed once per value may
	 * still be written by every value of the object, so being given more than
	 * once is judged within the value alone.
	 *
	 * @param objectField
	 *   the object field the value was given to
	 * @param objectName
	 *   the name the document gave it under, which the paths of the fields
	 *   inside are built from
	 * @param value
	 *   the value, an object of its own
	 * @param location
	 *   where the value sits in the document, used to point at errors
	 * @param encounter
	 * @param targetDoc
	 *   the document being built, which the fields are added to
	 * @param childDocs
	 *   where the values of nested object fields land as documents of their
	 *   own
	 * @param nestedList
	 *   concrete name of the nested list the value sits below, or {@code
	 *   null} when the target is the index's own document. Decides the
	 *   namespace the paths inside resolve in
	 * @param keysSeen
	 *   what every value of a keyed object field read for its key, shared
	 *   across the whole document so a key reaches one value wherever its
	 *   list sits
	 * @param errors
	 *   where problems with the value are collected
	 */
	private void indexObjectValue(
		Field objectField,
		String objectName,
		Document value,
		ObjectLocation location,
		IndexEncounterImpl encounter,
		org.apache.lucene.document.Document targetDoc,
		MutableList<org.apache.lucene.document.Document> childDocs,
		String nestedList,
		MutableSet<Pair<String, String>> keysSeen,
		MutableList<ErrorMessage> errors
	) {
		var valuesSeen = Sets.mutable.<Pair<String, String>>empty();
		var fieldsFound = Sets.mutable.<String>empty();
		var childCounts = Maps.mutable.<String, Integer>empty();

		/*
		 * The locales this value's fields were given in, so the locales it
		 * left empty can be filled from the ones it gave - per value, because
		 * each object value is its own unit of translation.
		 */
		var localized = schema.hasLocaleFallback()
			? Maps.mutable.<String, LocalizedValues>empty()
			: null;

		for(var inner : value.fields()) {
			var path = objectName + '.' + inner.name();

			/*
			 * Only the fields declared directly inside this object. The path
			 * resolves in the namespace the target document reads from - the
			 * index's own fields, or those of the nested list's values - and
			 * a name that resolves elsewhere in it was never part of this
			 * object: a root pattern that happens to match, or a field of an
			 * object further in, which only a name reaching past the object
			 * it was given to can name.
			 */
			var resolved = nestedList == null
				? schema.getField(path)
				: schema.getNestedField(path).map(IndexSchema.NestedField::field);

			if(resolved.isEmpty()
				|| !schema.getEnclosingObjectOf(resolved.get(), path)
					.filter(objectName::equals)
					.isPresent()) {
				errors.add(
					ERROR_FIELD_NOT_FOUND.toMessage(
						location.forField(inner.name()),
						"name", inner.name()
					)
				);
				continue;
			}

			var innerField = resolved.get();

			if(innerField.isObject()) {
				if(inner.locale() != null) {
					errors.add(
						ERROR_LOCALE_NOT_ALLOWED.toMessage(
							location.forField(inner.name()),
							"name", inner.name(),
							"locale", inner.locale()
						)
					);
					continue;
				}

				if(!valuesSeen.add(Tuples.pair(inner.name(), (String) null))
					&& !innerField.isMultiple()) {
					errors.add(
						ERROR_NOT_MULTIPLE.toMessage(
							location.forField(inner.name()),
							"name", inner.name()
						)
					);
					continue;
				}

				var position = childCounts.merge(inner.name(), 1, Integer::sum) - 1;

				if(!(inner.value() instanceof Document subDocument)) {
					errors.add(
						ERROR_NOT_A_DOCUMENT.toMessage(
							location.forField(inner.name()).forIndex(position),
							"name", inner.name()
						)
					);
					continue;
				}

				if(duplicateObjectKey(
					path, inner.name(), innerField, subDocument,
					location.forField(inner.name()).forIndex(position),
					keysSeen, errors
				)) {
					continue;
				}

				if(innerField.isNestedObject()) {
					childDocs.add(
						childDocument(
							innerField,
							path,
							subDocument,
							location.forField(inner.name()).forIndex(position),
							encounter,
							childDocs,
							keysSeen,
							errors
						)
					);
				} else {
					indexObjectValue(
						innerField,
						path,
						subDocument,
						location.forField(inner.name()).forIndex(position),
						encounter,
						targetDoc,
						childDocs,
						nestedList,
						keysSeen,
						errors
					);
				}

				fieldsFound.add(inner.name());
				continue;
			}

			if(inner.value() instanceof Document) {
				errors.add(
					ERROR_UNEXPECTED_DOCUMENT.toMessage(
						location.forField(inner.name()),
						"name", inner.name()
					)
				);
				continue;
			}

			/*
			 * The locale of each value is resolved the way addDocument
			 * resolves it for a field of the index - a field inside an
			 * object holds its variants the same way.
			 */
			String tag = null;
			if(innerField.isLocaleSpecific()) {
				if(inner.locale() == null) {
					tag = innerField.getDefaultLocale();
				} else {
					var resolvedLocale = innerField.resolveLocale(inner.locale());
					if(resolvedLocale.isEmpty()) {
						errors.add(
							ERROR_LOCALE_NOT_DECLARED.toMessage(
								location.forField(inner.name()),
								"name", inner.name(),
								"locale", inner.locale()
							)
						);
						continue;
					}

					tag = resolvedLocale.get();
				}

				encounter.updateLocale(Locales.get(tag).orElseThrow());
			} else {
				if(inner.locale() != null) {
					errors.add(
						ERROR_LOCALE_NOT_ALLOWED.toMessage(
							location.forField(inner.name()),
							"name", inner.name(),
							"locale", inner.locale()
						)
					);
					continue;
				}

				encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
			}

			if(!valuesSeen.add(Tuples.pair(inner.name(), tag)) && !innerField.isMultiple()) {
				errors.add(
					tag == null
						? ERROR_NOT_MULTIPLE.toMessage(
							location.forField(inner.name()),
							"name", inner.name()
						)
						: ERROR_NOT_MULTIPLE_IN_LOCALE.toMessage(
							location.forField(inner.name()),
							"name", inner.name(),
							"locale", tag
						)
				);
				continue;
			}

			encounter.updateValue(path, innerField.getDef());

			try {
				for(var indexableField : innerField.getType().createFields(encounter, inner.value())) {
					targetDoc.add(indexableField);
				}
			} catch(ValidationException e) {
				errors.addAllIterable(e.getErrors());
				continue;
			}

			if(localized != null && tag != null) {
				localized
					.getIfAbsentPut(
						path,
						() -> new LocalizedValues(innerField, Maps.mutable.empty())
					)
					.byLocale()
					.getIfAbsentPut(tag, Lists.mutable::empty)
					.add(inner.value());
			}

			fieldsFound.add(inner.name());
		}

		/*
		 * Each object value fills its own missing locales from its own given
		 * ones - and only for a value the index is going to accept, the way
		 * addDocument holds off for a document being refused.
		 */
		if(localized != null && localized.notEmpty() && errors.isEmpty()) {
			fillMissingLocales(localized, encounter, targetDoc, errors);
		}

		// Being required means required in every value, not once per document
		var objectDef = objectField.getDef().getType().getObject();
		for(var entry : objectDef.getFieldsMap().entrySet()) {
			if(entry.getValue().getRequired() && !fieldsFound.contains(entry.getKey())) {
				errors.add(
					ERROR_REQUIRED_FIELD_MISSING.toMessage(
						location.forKey(entry.getKey()),
						"name", entry.getKey()
					)
				);
			}
		}
	}

	/**
	 * Check the key one value of a keyed object field reads, refusing it when
	 * an earlier value of the same list already read the same. Nothing else
	 * checks, and every place that names a value by its key relies on the
	 * name reaching one value.
	 *
	 * <p>A value with no key at all is left to the required check inside it,
	 * which points at the field rather than at a duplicate that is not there.
	 *
	 * @param path
	 *   concrete dotted path of the object field, which keeps the keys of
	 *   same-named lists inside different objects apart
	 * @param name
	 *   the name the value was given under, used to point at errors
	 * @param objectField
	 *   the object field the value was given to
	 * @param value
	 *   the value, a document of its own
	 * @param location
	 *   where the value sits in the document
	 * @param keysSeen
	 *   what every keyed value of the document read so far
	 * @param errors
	 *   where a duplicate is reported
	 * @return
	 *   whether the value duplicates an earlier one and has to be skipped
	 */
	private static boolean duplicateObjectKey(
		String path,
		String name,
		Field objectField,
		Document value,
		ObjectLocation location,
		MutableSet<Pair<String, String>> keysSeen,
		MutableList<ErrorMessage> errors
	) {
		var key = objectField.getObjectKey();
		if(key == null) {
			return false;
		}

		var reads = value.get(key);
		if(reads == null || keysSeen.add(Tuples.pair(path, String.valueOf(reads)))) {
			return false;
		}

		errors.add(
			ERROR_OBJECT_KEY_DUPLICATE.toMessage(
				location,
				"name", name,
				"key", key,
				"value", String.valueOf(reads)
			)
		);

		return true;
	}

	/**
	 * Change some of the fields of a document that is already indexed, leaving
	 * the rest of it as it is.
	 *
	 * <p>A patch carries its own primary key, the way a document does, and the
	 * document it names is read, changed and written back as one - so patches
	 * of the same document take effect in the order they are given, whether or
	 * not the index has been committed in between. What the fields of a patch
	 * mean is {@link DocumentPatch}; the merged document is then indexed as if
	 * it had been given whole, so a patch that leaves it failing validation is
	 * refused and changes nothing.
	 *
	 * <p>The document is read from the copy kept alongside the index, which an
	 * index set to keep nothing does not have.
	 *
	 * @return
	 *   {@code false} when nothing is indexed under the key, where the index is
	 *   left as it is - a patch says what to change about a document rather
	 *   than what should be there, so there is nothing to write without one
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 * @throws IndexSourceNotKeptException
	 *   if the index does not keep its documents, or if this document was
	 *   indexed while it did not. What the fields of the document are can not
	 *   be told from the index alone, so merging into it would drop whatever
	 *   the patch did not mention
	 * @throws ValidationException
	 *   if the patch names no primary key, or if the document it leaves behind
	 *   is not one the definition accepts
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IOException
	 */
	public boolean updateDocument(DocumentPatch patch) throws IOException {
		/*
		 * Taken before the sync lock, like every write - the addDocument below
		 * takes both again on the same thread, which the gate allows.
		 */
		writeGate.readLock().lock();
		syncLock.readLock().lock();
		try {
			checkModifiable();

			var field = primaryKeyField();
			var primaryKey = patch.get(field.getName());
			if(primaryKey == null) {
				throw new ValidationException(
					ERROR_PRIMARY_KEY_REQUIRED.toMessage(
						ObjectLocation.root().forField(field.getName()),
						"name", field.getName()
					)
				);
			}

			var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
			encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
			encounter.updateValue(field.getName(), field.getDef());

			/*
			 * The key of a patch is held to what the key of a document is held
			 * to, so a key of the wrong type is refused as a mistake in the
			 * patch, with the code the type gives a document.
			 */
			field.getType().createFields(encounter, primaryKey);
			var term = field.getType().createPrimaryKeyTerm(encounter, primaryKey);

			/*
			 * A patch that names nothing but signal fields is applied to their
			 * doc values alone, which touches neither the copy of the document
			 * nor the rest of what was indexed for it - so it needs no copy to
			 * merge into, and costs what writing a number per segment costs
			 * rather than what indexing the document costs.
			 */
			var signals = signalChanges(patch, field);
			if(signals != null) {
				return updateSignals(term, encounter, signals);
			}

			if(!schema.isSourceStored()) {
				throw new IndexSourceNotKeptException(id);
			}

			/*
			 * Held across the read and the write, so that another update of the
			 * same document can not read what is there now and write its own
			 * merge over the one this makes. Taken again by addDocument below,
			 * which is the same lock on the same thread.
			 */
			var documentLock = lockFor(term.bytes());
			documentLock.lock();
			try {
				var current = readSource(term);
				if(current == null) {
					return false;
				}

				/*
				 * The copy holds no signal fields, so a signal field the patch
				 * empties is missing from the merge the same way one it never
				 * named is. It is stated exactly, so the value the index holds
				 * for it is not carried over.
				 */
				var statedSignals = patch.changes()
					.collect(DocumentPatch.Change::field)
					.select(name -> SignalValues.isSignal(schema, name))
					.toSet();

				/*
				 * The copy can hold values of fields the definition dropped
				 * after the document was written. Indexing refuses them, so
				 * they are removed before the patch is applied. A patch that
				 * names such a field itself is still refused.
				 */
				addDocument(patch.applyTo(withoutDroppedFields(current)), statedSignals);
				return true;
			} finally {
				documentLock.unlock();
			}
		} finally {
			syncLock.readLock().unlock();
			writeGate.readLock().unlock();
		}
	}

	/**
	 * Get the changes of a patch as changes to signal fields, when that is all
	 * the patch holds beside the primary key.
	 *
	 * <p>A change qualifies when it replaces a signal field whole with at most
	 * one value. A patch holding any other change - another field, a value
	 * added to the field, a place inside it - goes through the copy of the
	 * document, where the signal fields it names are carried along the way
	 * every other field is.
	 *
	 * @return
	 *   the changes to signal fields, or {@code null} when the patch holds
	 *   anything else
	 */
	private ListIterable<DocumentPatch.Change> signalChanges(DocumentPatch patch, Field primaryKey) {
		if(!schema.hasSignalFields()) {
			return null;
		}

		var changes = Lists.mutable.<DocumentPatch.Change>empty();
		for(var change : patch.changes()) {
			if(change.field().equals(primaryKey.getName())) {
				continue;
			}

			if(change.inner() != null
				|| !(change.selector() instanceof DocumentPatch.Selector.All)
				|| change.values().size() > 1
				|| !SignalValues.isSignal(schema, change.field())) {
				return null;
			}

			changes.add(change);
		}

		/*
		 * A patch naming nothing but the key changes nothing, and is left to
		 * the path that reads and writes the document back as it is - which
		 * is also what tells the caller whether the key is there.
		 */
		return changes.isEmpty() ? null : changes;
	}

	/**
	 * Replace the values of signal fields of one document in place, leaving
	 * everything else indexed for it as it is.
	 *
	 * @param term
	 *   the key of the document
	 * @param encounter
	 *   the encounter the key was built with, pointed at each field in turn
	 * @param changes
	 *   the changes, each to one signal field
	 * @return
	 *   whether a document was found under the key
	 * @throws ValidationException
	 *   if a value is not one its field accepts
	 * @throws IOException
	 */
	private boolean updateSignals(
		Term term,
		IndexEncounterImpl encounter,
		ListIterable<DocumentPatch.Change> changes
	) throws IOException {
		var fields = new org.apache.lucene.document.Field[changes.size()];
		var values = Maps.mutable.<String, Object>empty();

		for(var i = 0; i < fields.length; i++) {
			var change = changes.get(i);
			var field = schema.getField(change.field()).orElseThrow();
			encounter.updateValue(field.getName(), field.getDef());

			if(change.values().isEmpty()) {
				/*
				 * Named and given nothing empties the field, which for doc
				 * values is a field with no value for the document - the same
				 * as a document that never held one.
				 */
				fields[i] = new NumericDocValuesField(
					FieldNames.name(field.getName(), null, FieldNames.SORT),
					(Long) null
				);
				values.put(field.getName(), null);
			} else {
				var written = field.getType().createSignalField(
					encounter,
					change.values().getFirst().value()
				);
				fields[i] = (org.apache.lucene.document.Field) written;
				values.put(
					field.getName(),
					field.getType().readSignalValue(written.numericValue().longValue())
				);
			}
		}

		/*
		 * Held so that a whole document written for the same key cannot read
		 * what it carries over between this deciding the key is there and
		 * writing the values - the two would then race for the doc values,
		 * and Lucene applies the later of them.
		 */
		var documentLock = lockFor(term.bytes());
		documentLock.lock();
		try {
			if(!exists(term)) {
				return false;
			}

			/*
			 * The values of an object field carry the key of their document
			 * too, so the update reaches them as well. Harmless: a signal is
			 * read for documents, and a value of an object field is never
			 * asked for one.
			 */
			writer.updateDocValues(term, fields);
			rememberSignals(term.bytes(), values);
		} finally {
			documentLock.unlock();
		}

		var log = this.changeLog;
		if(log != null) {
			log.record(term.bytes());
		}

		markModified(1);
		return true;
	}

	/**
	 * Get whether a document is indexed under a key, as of everything written
	 * so far.
	 */
	private boolean exists(Term term) throws IOException {
		synchronized(mergeLock) {
			var pending = pendingSources.get(term.bytes());
			if(pending != null) {
				return pending != DELETED;
			}

			return mergeReaderDoc(term) >= 0;
		}
	}

	/**
	 * Get the values the signal fields hold for a key, as of everything
	 * written so far.
	 *
	 * @return
	 *   the values by field, {@code null} for a field holding nothing - or
	 *   {@code null} when nothing is indexed under the key
	 */
	private MapIterable<String, Object> currentSignals(Term term) throws IOException {
		synchronized(mergeLock) {
			var pending = pendingSources.get(term.bytes());
			if(pending == DELETED) {
				return null;
			}

			/*
			 * A whole write remembers every signal field of the document, and
			 * a refresh only the ones it touched - the rest are in the reader,
			 * which is where the refresh found the document.
			 */
			var signals = pendingSignals.get(term.bytes());
			var doc = -1;
			if(signals == null || signals.size() < schema.getSignalFields().size()) {
				doc = mergeReaderDoc(term);
				if(doc < 0 && signals == null) {
					return null;
				}
			}

			return valuesOf(
				SignalValues.withValues(schema, mergeReader, doc, new Document(), signals)
			);
		}
	}

	/**
	 * Get the signal fields of a document by name.
	 */
	private static MapIterable<String, Object> valuesOf(Document document) {
		var values = Maps.mutable.<String, Object>empty();
		for(var value : document.fields()) {
			values.put(value.name(), value.value());
		}

		return values;
	}

	/**
	 * Find the document a key names in the merge reader, opening or reopening
	 * the reader first when what it holds cannot be trusted.
	 *
	 * @return
	 *   the id of the document within the reader, or {@code -1} when it holds
	 *   none under the key
	 */
	private int mergeReaderDoc(Term term) throws IOException {
		if(mergeReaderStale || mergeReader == null) {
			/*
			 * The index was written in a way the remembered sources could
			 * not record, so the reader is the only thing that can answer -
			 * and reopening it makes it hold everything remembered as well.
			 */
			refreshMergeReader();
		}

		var searcher = new IndexSearcher(mergeReader);
		var hits = searcher.search(parentsOnly(new TermQuery(term)), 1);
		return hits.totalHits.value() == 0 ? -1 : hits.scoreDocs[0].doc;
	}

	/**
	 * Read the stored copy of the document a term names, taking it from what
	 * has been written since the merge reader was opened when it is there.
	 *
	 * @return
	 *   the document, or {@code null} when nothing is indexed under the key
	 * @throws IndexSourceNotKeptException
	 *   if the document is indexed without a copy of what it was given, which
	 *   is how one indexed while the index kept nothing looks
	 */
	private Document readSource(Term term) throws IOException {
		synchronized(mergeLock) {
			if(mergeReaderStale) {
				/*
				 * The index was written in a way the remembered sources could
				 * not record, so the reader is the only thing that can answer -
				 * and reopening it makes it hold everything remembered as well.
				 */
				refreshMergeReader();
			}

			var pending = pendingSources.get(term.bytes());
			if(pending == DELETED) {
				return null;
			}

			/*
			 * The copy leaves the signal fields out, so they are filled in
			 * beside it: from what was remembered for the key when it was
			 * written or refreshed since the reader was opened, and from the
			 * doc values of the reader for the rest.
			 */
			var signals = pendingSignals.get(term.bytes());

			if(pending != null) {
				if(pending == PRESENT) {
					throw new IndexSourceNotKeptException(id);
				}

				return SignalValues.withValues(
					schema,
					mergeReader,
					-1,
					DocumentSource.decode(new BytesRef(pending)),
					signals
				);
			}

			var doc = mergeReaderDoc(term);
			if(doc < 0) {
				return null;
			}

			var stored = mergeReader.storedFields().document(doc, Set.of(FieldNames.SOURCE));

			var source = stored.getBinaryValue(FieldNames.SOURCE);
			if(source == null) {
				/*
				 * Indexed while the index kept nothing. The stored fields could
				 * be read back into something document shaped, but only the
				 * fields that happen to be stored, so a merge into it would
				 * quietly drop the rest.
				 */
				throw new IndexSourceNotKeptException(id);
			}

			var document = SignalValues.withValues(
				schema,
				mergeReader,
				doc,
				DocumentSource.decode(source),
				signals
			);

			/*
			 * A field that stopped being a signal under allowStaleDocuments
			 * holds its value only in the doc values. Without this, a patch of
			 * another field writes the document again without the value.
			 */
			return SignalValues.withFormerSignalValues(schema, mergeReader, doc, document);
		}
	}

	/**
	 * Remove from a document the values of fields that the definition of this
	 * index does not have.
	 *
	 * <p>The definition can drop a field while documents hold values for it.
	 * The stored copy of such a document keeps those values, and a read of
	 * the document returns them. The index no longer indexes them, and
	 * {@link #addDocument(Document)} refuses a document that gives them. Use
	 * this method before you write a stored copy again, for example the copy
	 * of a document that a reindex reads from this index. Fields inside
	 * objects are removed by the same rule.
	 *
	 * <p>The call does no I/O and does not change the index. It is safe to call
	 * from any thread.
	 *
	 * @param document
	 *   a document read from the stored copy of this index
	 * @return
	 *   the same document when it holds only fields the definition has,
	 *   otherwise a copy without the values of the other fields
	 */
	public Document withoutDroppedFields(Document document) {
		return withoutDroppedFields(document, null, null);
	}

	/**
	 * Remove the values of dropped fields from a document or from one value of
	 * an object field. The names resolve the way {@link #indexObjectValue}
	 * resolves them, so a value is kept exactly when indexing does not refuse
	 * it as unknown.
	 *
	 * @param objectName
	 *   concrete name of the object the document is a value of, or {@code
	 *   null} at the root
	 * @param nestedList
	 *   concrete name of the nested list the value sits below, or {@code
	 *   null} when the paths resolve in the fields of the index
	 */
	private Document withoutDroppedFields(
		Document document,
		String objectName,
		String nestedList
	) {
		var kept = new ArrayList<Document.Value>(document.fields().length);
		var changed = false;

		for(var value : document.fields()) {
			var path = objectName == null
				? value.name()
				: objectName + '.' + value.name();

			Optional<Field> resolved;
			if(objectName == null) {
				resolved = schema.getField(path);
			} else {
				resolved = (nestedList == null
					? schema.getField(path)
					: schema.getNestedField(path).map(IndexSchema.NestedField::field))
					.filter(field -> schema.getEnclosingObjectOf(field, path)
						.filter(objectName::equals)
						.isPresent());
			}

			if(resolved.isEmpty()) {
				changed = true;
				continue;
			}

			var field = resolved.get();
			if(field.isObject() && value.value() instanceof Document inner) {
				var pruned = withoutDroppedFields(
					inner,
					path,
					field.isNestedObject() ? path : nestedList
				);

				if(pruned != inner) {
					kept.add(new Document.Value(value.name(), pruned, value.locale()));
					changed = true;
					continue;
				}
			}

			kept.add(value);
		}

		return changed
			? new Document(kept.toArray(Document.Value[]::new))
			: document;
	}

	/**
	 * Remember the copy of a document that was just written, so that the next
	 * update of it reads what is there now rather than what the merge reader
	 * was opened on.
	 */
	private void rememberSource(BytesRef primaryKey, byte[] source) {
		synchronized(mergeLock) {
			var key = BytesRef.deepCopyOf(primaryKey);

			var previous = pendingSources.put(key, source);
			if(previous != null) {
				pendingSourceBytes -= PENDING_ENTRY_OVERHEAD + previous.length;
			}

			pendingSourceBytes += PENDING_ENTRY_OVERHEAD + source.length;

			if(pendingSourceBytes > MAX_PENDING_SOURCE_BYTES) {
				/*
				 * Forgotten rather than reopened here and now: an index that is
				 * only written to would pay for a reader nothing ever reads,
				 * and the next update that needs one reopens it itself.
				 */
				forgetSources();
				mergeReaderStale = true;
			}
		}
	}

	/**
	 * Remember what the signal fields of a document hold after a write or a
	 * refresh of it, so that a read of the document before the merge reader
	 * is reopened answers with those rather than with the reader's doc
	 * values. A refresh names only the fields it touched, and the entry keeps
	 * what earlier refreshes said about the others.
	 *
	 * @param values
	 *   the values by field, {@code null} for a field left holding nothing
	 */
	private void rememberSignals(BytesRef primaryKey, MapIterable<String, Object> values) {
		synchronized(mergeLock) {
			var key = BytesRef.deepCopyOf(primaryKey);
			var held = pendingSignals.get(key);
			if(held == null) {
				held = Maps.mutable.empty();
				pendingSignals.put(key, held);
				pendingSourceBytes += PENDING_ENTRY_OVERHEAD;
			}

			var into = held;
			values.forEachKeyValue(into::put);

			if(pendingSourceBytes > MAX_PENDING_SOURCE_BYTES) {
				forgetSources();
				mergeReaderStale = true;
			}
		}
	}

	/**
	 * Remember that a document was removed, so that an update of it is told it
	 * is gone rather than reading it from a reader opened before the removal.
	 */
	private void rememberRemoved(BytesRef primaryKey) {
		synchronized(mergeLock) {
			var key = BytesRef.deepCopyOf(primaryKey);
			var previous = pendingSources.put(key, DELETED);
			if(previous != null) {
				pendingSourceBytes -= PENDING_ENTRY_OVERHEAD + previous.length;
			}

			pendingSourceBytes += PENDING_ENTRY_OVERHEAD;

			if(pendingSignals.remove(key) != null) {
				pendingSourceBytes -= PENDING_ENTRY_OVERHEAD;
			}
		}
	}

	/**
	 * Give up on saying what has been written since the merge reader was
	 * opened, for a change that can not be recorded document by document.
	 */
	private void invalidateMergeReader() {
		synchronized(mergeLock) {
			forgetSources();
			mergeReaderStale = true;
		}
	}

	private void forgetSources() {
		pendingSources.clear();
		pendingSignals.clear();
		pendingSourceBytes = 0;
	}

	/**
	 * Open the merge reader on what the writer holds now. Everything remembered
	 * is in the reader once this returns, which is what lets it be forgotten.
	 */
	private void refreshMergeReader() throws IOException {
		var reopened = mergeReader == null
			? DirectoryReader.open(writer)
			: DirectoryReader.openIfChanged(mergeReader, writer);

		if(reopened != null) {
			if(mergeReader != null) {
				mergeReader.close();
			}

			mergeReader = reopened;
		}

		forgetSources();
		mergeReaderStale = false;
	}

	private void closeMergeReader() {
		synchronized(mergeLock) {
			forgetSources();
			mergeReaderStale = false;

			if(mergeReader != null) {
				try {
					mergeReader.close();
				} catch(IOException e) {
					logger.atWarn()
						.addKeyValue("index", id)
						.setCause(e)
						.log("Could not close the reader partial updates read; " + e.getMessage());
				}

				mergeReader = null;
			}
		}
	}

	private ReentrantLock lockFor(BytesRef primaryKey) {
		return documentLocks[bucketOf(primaryKey)];
	}

	/**
	 * Get the locks covering a set of documents, in the order they have to be
	 * taken. A removal by query takes every lock in the same order, and
	 * everything else takes one lock at a time. The fixed order stops two
	 * callers that take more than one lock from deadlocking each other.
	 */
	private ReentrantLock[] locksFor(Term[] terms) {
		var buckets = new TreeSet<Integer>();
		for(var term : terms) {
			buckets.add(bucketOf(term.bytes()));
		}

		var locks = new ReentrantLock[buckets.size()];
		var i = 0;
		for(var bucket : buckets) {
			locks[i++] = documentLocks[bucket];
		}

		return locks;
	}

	private int bucketOf(BytesRef primaryKey) {
		return Math.floorMod(primaryKey.hashCode(), documentLocks.length);
	}

	/**
	 * Read a primary key that arrived as text into the value the key field
	 * holds, so that a key taken from a URL names the same document as the
	 * same key given as JSON.
	 *
	 * Text that is not a value of the key field is returned as it came, and
	 * refused where it is used.
	 *
	 * @param text
	 * @return
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 */
	public Object parsePrimaryKey(String text) {
		return primaryKeyField().getType().primaryKeyFromText(text);
	}

	/**
	 * Remove the document indexed under a primary key.
	 *
	 * Removal is desired state the way indexing is: a key nothing was indexed
	 * under leaves the index as it is rather than failing, so the same request
	 * can be sent again. What is removed stops being searchable once the index
	 * is committed, which is also what pushes the removal to the remote.
	 *
	 * @param primaryKey
	 *   the key as the type of the key field holds it - text for a string key,
	 *   a whole number for a numeric one
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 * @throws IndexInvalidQueryValueException
	 *   if the key is not a value the key field can hold
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IOException
	 */
	public void deleteDocument(Object primaryKey) throws IOException {
		deleteDocuments(Lists.immutable.of(primaryKey));
	}

	/**
	 * Remove the documents indexed under several primary keys, as one change to
	 * the index. Every key is read before anything is removed, so a key the
	 * index refuses leaves the whole call without effect.
	 *
	 * @param primaryKeys
	 * @return
	 *   how many keys were taken, which is how many were given - a key nothing
	 *   was indexed under is not an error and counts with the rest
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 * @throws IndexInvalidQueryValueException
	 *   if a key is not a value the key field can hold
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IOException
	 */
	public int deleteDocuments(ListIterable<Object> primaryKeys) throws IOException {
		writeGate.readLock().lock();
		syncLock.readLock().lock();
		try {
			checkModifiable();

			if(primaryKeys.isEmpty()) {
				return 0;
			}

			var field = primaryKeyField();
			var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
			encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
			encounter.updateValue(field.getName(), field.getDef());

			var terms = new Term[primaryKeys.size()];
			for(var i = 0; i < terms.length; i++) {
				terms[i] = field.getType().createPrimaryKeyTerm(encounter, primaryKeys.get(i));
			}

			/*
			 * Held over the removal so that a partial update of one of these
			 * documents can not have read it just before and write its merge
			 * back afterwards, which would bring the document back.
			 */
			var locks = locksFor(terms);
			for(var lock : locks) {
				lock.lock();
			}

			try {
				/*
				 * The values of an object field carry the key of the document
				 * they belong to, so the term takes the whole block with it -
				 * the same way replacing a document by its key does.
				 */
				writer.deleteDocuments(terms);

				for(var term : terms) {
					rememberRemoved(term.bytes());
				}
			} finally {
				for(var i = locks.length - 1; i >= 0; i--) {
					locks[i].unlock();
				}
			}

			var log = this.changeLog;
			if(log != null) {
				for(var term : terms) {
					log.record(term.bytes());
				}
			}

			markModified(terms.length);
			return terms.length;
		} finally {
			syncLock.readLock().unlock();
			writeGate.readLock().unlock();
		}
	}

	/**
	 * Remove every document a query matches, whether or not the index has a
	 * primary key.
	 *
	 * The clauses are the ones a search is written with and mean the same here,
	 * so what a search brings back is what a delete of those clauses removes.
	 * Documents indexed since the last commit are removed as well, and are not
	 * part of the count - nothing is searchable until it has been committed.
	 *
	 * <p>A partial update that runs at the same time takes effect either
	 * before the removal or after it. When it runs after, it finds no document
	 * where the removal took one. Every write of a document by its primary key
	 * waits while the removal runs.
	 *
	 * @param clauses
	 *   what a document has to satisfy to be removed, all of them. An empty
	 *   list matches every document and empties the index. Only an empty list
	 *   does that: clauses that match every document whatever the index holds
	 *   are refused
	 * @param locale
	 *   the locale locale specific fields are matched in (BCP 47), or
	 *   {@code null} to leave every field to its own default locale
	 * @return
	 *   how many of the documents that were searchable at that moment the query
	 *   matched
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws ValidationException
	 *   with the code {@code document:delete:query_matches_all} if the clauses
	 *   are not empty but match every document whatever the index holds, such
	 *   as a {@code not} around a clause that cannot match. Nothing is removed
	 * @throws IOException
	 */
	public int deleteByQuery(ListIterable<Query> clauses, String locale) throws IOException {
		writeGate.readLock().lock();
		syncLock.readLock().lock();
		try {
			checkModifiable();

			if(locale != null && Locales.resolve(locale).isEmpty()) {
				throw new IndexQueryException(ERROR_UNSUPPORTED_SEARCH_LOCALE, "locale", locale);
			}

			var compiler = new QueryCompiler(schema, locale, nestedParents, caches.automata());
			var compiled = compiler.compile(clauses);

			/*
			 * A client that builds the clauses from a list of conditions can
			 * send a not around a list that held no values. A search reads
			 * that as every document, and a delete of it would empty the
			 * index. Only an empty list of clauses asks for that.
			 */
			if(!clauses.isEmpty() && QueryCompiler.matchesEveryDocument(compiled)) {
				throw new ValidationException(
					ERROR_DELETE_MATCHES_ALL.toMessage(Location.create("query"))
				);
			}

			var documents = parentsOnly(compiled, compiler, clauses);

			int matched;
			try(var handle = searcherManager.acquire()) {
				matched = handle.getSearcher().count(documents);
			}

			/*
			 * Which keys go has to be written down before they are gone -
			 * recorded ahead of the removal, so a failure between the two
			 * leaves the log saying more than changed rather than less.
			 */
			var log = this.changeLog;
			if(log != null) {
				recordMatches(log, documents);
			}

			/*
			 * Which documents the query removes is not known key by key, so
			 * every document lock is held over the removal, in the order
			 * locksFor takes them. Otherwise a partial update could read a
			 * document just before the removal and write its merge back
			 * after it, which brings the document back.
			 */
			for(var lock : documentLocks) {
				lock.lock();
			}

			try {
				writer.deleteDocuments(withNestedValues(documents));

				/*
				 * Nothing remembered can be trusted to still be there. Forgotten
				 * under the locks, so an update that waited for them reads the
				 * index as the removal left it.
				 */
				invalidateMergeReader();
			} finally {
				for(var i = documentLocks.length - 1; i >= 0; i--) {
					documentLocks[i].unlock();
				}
			}

			/*
			 * The count only covers what was searchable, while the removal also
			 * takes documents indexed since the last commit - so a query that
			 * matched nothing may still have changed the index, and counts as
			 * one change rather than none.
			 */
			markModified(Math.max(matched, 1));
			return matched;
		} finally {
			syncLock.readLock().unlock();
			writeGate.readLock().unlock();
		}
	}

	/**
	 * Widen a query of documents to the values of the object fields of those
	 * documents, which are Lucene documents of their own sitting in the same
	 * block. A value left behind by a document that is gone would go on
	 * answering {@code nested} clauses for a document that no longer says it.
	 *
	 * @param documents
	 *   a query matching documents of the index only, as
	 *   {@link #parentsOnly(org.apache.lucene.search.Query)} leaves it
	 * @return
	 */
	private org.apache.lucene.search.Query withNestedValues(
		org.apache.lucene.search.Query documents
	) {
		if(!schema.hasNestedFields()) {
			return documents;
		}

		return new BooleanQuery.Builder()
			.add(documents, BooleanClause.Occur.SHOULD)
			.add(
				new ToChildBlockJoinQuery(documents, nestedParents),
				BooleanClause.Occur.SHOULD
			)
			.build();
	}

	/**
	 * Get the field documents of this index are named by.
	 *
	 * @return
	 *   empty when the definition declares no primary key, where every document
	 *   indexed is a new one rather than replacing anything
	 */
	public Optional<Field> getPrimaryKey() {
		return schema.getPrimaryKey();
	}

	/**
	 * Get the field documents of this index are named by.
	 *
	 * @return
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 */
	private Field primaryKeyField() {
		return schema.getPrimaryKey().orElseThrow(() -> new IndexNoPrimaryKeyException(id));
	}

	/**
	 * Read the stored copy of the document a primary key names, formatted as it
	 * was indexed.
	 *
	 * <p>The read is answered from the last commit, so a document indexed since
	 * then is not returned and one removed since then still is. Reading holds
	 * the index against a synchronization pull while it runs.
	 *
	 * <p>An index that keeps no copy of its documents answers with the fields
	 * it stores and the signal values it holds, and leaves out the rest.
	 * {@link #checkReadable()} says whether a whole document can be read back.
	 *
	 * @param primaryKey
	 *   the key as the type of the key field holds it - text for a string key,
	 *   a whole number for a numeric one. {@link #parsePrimaryKey(String)}
	 *   reads a key that arrived as text into that type
	 * @return
	 *   the document, or {@code null} when nothing is indexed under the key
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key, so no document can be named
	 * @throws IndexInvalidQueryValueException
	 *   if the key is not a value the primary key field holds
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 * @throws IOException
	 */
	public Document getDocument(Object primaryKey) throws IOException {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			var primaryKeyField = primaryKeyField();

			try(var handle = searcherManager.acquire()) {
				var searcher = handle.getSearcher();

				var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
				encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
				encounter.updateValue(primaryKeyField.getName(), primaryKeyField.getDef());

				var primaryKeyTerm = primaryKeyField.getType()
					.createPrimaryKeyTerm(encounter, primaryKey);
				/*
				 * The values of object fields carry the primary key of their
				 * document too, so the lookup has to say which of the block it
				 * wants.
				 */
				var query = parentsOnly(new TermQuery(primaryKeyTerm));

				var hits = searcher.search(query, 1);
				if(hits.totalHits.value() == 0) {
					return null;
				}

				var doc = documentCache.read(
					searcher,
					searcher.storedFields(),
					hits.scoreDocs[0].doc,
					null
				);
				SignalValues.fill(schema, searcher.getIndexReader(), hits.scoreDocs[0].doc, doc, null);

				var reader = DocumentReader.everyVariant(schema, Sets.immutable.<String>empty());
				if(reader.needsChildren()) {
					/*
					 * Without a copy, the values of the document's nested
					 * lists are read out of their own documents and handed
					 * along, so the document comes back with them inside.
					 */
					var children = readChildren(
						searcher,
						new int[] { hits.scoreDocs[0].doc },
						reader::wantsChildren
					);

					return reader.read(doc, children.get(hits.scoreDocs[0].doc));
				}

				return reader.read(doc);
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Get how many documents the index holds, as a search sees it - the last
	 * commit, without anything indexed since.
	 *
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 * @throws IOException
	 */
	public long getDocumentCount() throws IOException {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			try(var handle = searcherManager.acquire()) {
				return handle.getSearcher().count(parentsOnly(new MatchAllDocsQuery()));
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Read the stored copy of the document a primary key term names, seeing
	 * everything written so far whether committed or not. The term is a key as
	 * Lucene indexed it - what a {@link ChangeLog} records - comparable only
	 * between indexes whose primary key fields share a name and type.
	 *
	 * <p>Answering from what is not committed yet takes the writer, so only
	 * the node writing the index can ask.
	 *
	 * @param keyTerm
	 * @return
	 *   the document, or {@code null} when nothing is indexed under the key
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key
	 * @throws IndexSourceNotKeptException
	 *   if the index keeps no copy of its documents, or the document was
	 *   indexed while it kept none
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IOException
	 */
	public Document getDocumentByKeyTerm(BytesRef keyTerm) throws IOException {
		syncLock.readLock().lock();
		try {
			checkModifiable();

			var field = primaryKeyField();
			if(!schema.isSourceStored()) {
				throw new IndexSourceNotKeptException(id);
			}

			var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
			encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
			encounter.updateValue(field.getName(), field.getDef());

			return readSource(new Term(encounter.name(FieldNames.PRIMARY_KEY), keyTerm));
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Remove the document a primary key term names, the way
	 * {@link #deleteDocument(Object)} removes one named by its value. The term
	 * is a key as Lucene indexed it - what a {@link ChangeLog} of an index
	 * with the same primary key field records - so a caller catching this
	 * index up against another can take a removal over without decoding the
	 * key.
	 *
	 * @param keyTerm
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IOException
	 */
	public void deleteDocumentByKeyTerm(BytesRef keyTerm) throws IOException {
		writeGate.readLock().lock();
		syncLock.readLock().lock();
		try {
			checkModifiable();

			var field = primaryKeyField();
			var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
			encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
			encounter.updateValue(field.getName(), field.getDef());

			var term = new Term(
				encounter.name(FieldNames.PRIMARY_KEY),
				BytesRef.deepCopyOf(keyTerm)
			);

			/*
			 * Held like deleteDocuments holds it, so a partial update that read
			 * the document just before cannot write its merge back afterwards
			 * and bring the document back.
			 */
			var lock = lockFor(term.bytes());
			lock.lock();
			try {
				writer.deleteDocuments(term);
				rememberRemoved(term.bytes());
			} finally {
				lock.unlock();
			}

			var log = this.changeLog;
			if(log != null) {
				log.record(term.bytes());
			}

			markModified(1);
		} finally {
			syncLock.readLock().unlock();
			writeGate.readLock().unlock();
		}
	}

	/**
	 * Read documents back out of this index, in the order of their primary
	 * keys, so that a caller can take out everything the index holds without
	 * knowing what to ask for.
	 *
	 * <p>The order is the order of the primary key terms: what a whole number
	 * key counts as, and the UTF-8 bytes of a text one. It depends on the keys
	 * alone, so it is the same whatever order the documents were indexed in,
	 * and merges, removals and pulls do not move a document within it. That is
	 * what lets a caller stop and pick up again from the key it last read,
	 * without a token standing for a position.
	 *
	 * <p>One call answers from one searcher, so what it hands over is the
	 * index at one moment - the last commit, as a search reads it, rather than
	 * everything written so far. Between two calls it is not: a document indexed
	 * under a key the reading has already passed is never handed over, and one
	 * changed after it was read is handed over as it was. Reading an index
	 * that is being written and needing everything means tracking the changes
	 * alongside - see {@link #beginChangeTracking()}.
	 *
	 * <p>How much one call reads is the caller's to bound. Reading holds the
	 * index against a pull for as long as it runs, so a caller wanting
	 * everything asks for many bounded reads rather than one unbounded one.
	 *
	 * @param after
	 *   the key to carry on after, which is not itself handed over, or
	 *   {@code null} to start at the first document - a key nothing is indexed
	 *   under carries on from where it would have been
	 * @param limit
	 *   how many documents to read at most
	 * @param receiver
	 *   handed each document as it is read, in order
	 * @return
	 *   how many documents were handed over, which is fewer than {@code limit}
	 *   only at the end of the index
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key, without which the documents
	 *   have no order to be read in
	 * @throws IndexSourceNotKeptException
	 *   if the index keeps no copy of its documents, where what came back
	 *   would be what the fields happen to be stored as rather than the
	 *   documents
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 * @throws IOException
	 */
	public int scanDocuments(
		Object after,
		int limit,
		DocumentReceiver receiver
	) throws IOException {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			var primaryKeyField = primaryKeyField();
			if(!schema.isSourceStored()) {
				throw new IndexSourceNotKeptException(id);
			}

			var encounter = primaryKeyEncounter(primaryKeyField);

			/*
			 * Built before anything is read, so a key this index cannot hold is
			 * refused whether or not the index holds a document to compare it
			 * with.
			 */
			var from = after == null
				? null
				: primaryKeyField.getType().createPrimaryKeyTerm(encounter, after).bytes();

			try(var handle = searcherManager.acquire()) {
				var searcher = handle.getSearcher();
				var reader = searcher.getIndexReader();

				/*
				 * One merged view over the segments, which is what puts the
				 * keys of the whole index in one order - the terms of a single
				 * segment are only sorted among themselves.
				 */
				var terms = MultiTerms.getTerms(reader, encounter.name(FieldNames.PRIMARY_KEY));
				if(terms == null) {
					return 0;
				}

				var keys = terms.iterator();
				if(! seek(keys, from)) {
					return 0;
				}

				var liveDocs = MultiBits.getLiveDocs(reader);
				var storedFields = searcher.storedFields();
				var documents = DocumentReader.everyVariant(schema, Sets.immutable.<String>empty());

				var read = 0;
				PostingsEnum postings = null;

				while(read < limit) {
					postings = keys.postings(postings, PostingsEnum.NONE);

					var doc = documentOf(postings, liveDocs);
					if(doc != NO_DOCUMENT) {
						var stored = documentCache.read(searcher, storedFields, doc, null);
						SignalValues.fill(schema, reader, doc, stored, null);
						receiver.accept(documents.read(stored));

						read++;
					}

					if(keys.next() == null) {
						break;
					}
				}

				return read;
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Check what reading whole documents back refuses, before any is read.
	 *
	 * <p>{@link #getDocument(Object)} answers an index that keeps no copy of
	 * its documents with the parts it still holds. A caller handing documents
	 * on as they were indexed asks this first, so that an index with nothing
	 * whole to give is refused instead of answered in part.
	 *
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key
	 * @throws IndexSourceNotKeptException
	 *   if the index keeps no copy of its documents
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 */
	public void checkReadable() {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			// Called for the refusal it raises: a document is named by its key
			primaryKeyField();

			if(!schema.isSourceStored()) {
				throw new IndexSourceNotKeptException(id);
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Check that a key names a document this index could hold, before the key
	 * is used to look a document up or to write one.
	 *
	 * <p>A key that arrived as text is read into the type of the key field by
	 * {@link #parsePrimaryKey(String)}, which hands back text it could not
	 * read. This says whether the key field can hold what came out, so that a
	 * key taken from a URL is refused as a key on every request that carries
	 * one.
	 *
	 * @param primaryKey
	 *   the key as the type of the key field holds it
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key
	 * @throws IndexInvalidQueryValueException
	 *   if the key is not a value the primary key field holds
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 */
	public void checkPrimaryKey(Object primaryKey) {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			var primaryKeyField = primaryKeyField();
			primaryKeyField.getType()
				.createPrimaryKeyTerm(primaryKeyEncounter(primaryKeyField), primaryKey);
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Check what a {@link #scanDocuments scan} refuses before it reads a
	 * document, for a caller that cannot turn a refusal into its answer once
	 * it has started writing one.
	 *
	 * @param after
	 *   the key the scan carries on after, or {@code null} to start at the
	 *   first document
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key
	 * @throws IndexSourceNotKeptException
	 *   if the index keeps no copy of its documents
	 * @throws IndexInvalidQueryValueException
	 *   if the key is not a value the primary key field holds
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 */
	public void checkScannable(Object after) {
		syncLock.readLock().lock();
		try {
			checkReadable();

			if(after != null) {
				checkPrimaryKey(after);
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * An encounter that reads and writes the primary key field of this index.
	 */
	private IndexEncounterImpl primaryKeyEncounter(Field primaryKeyField) {
		var encounter = new IndexEncounterImpl(
			schema.getResources(),
			schema.isHighlightingInPostings()
		);
		encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
		encounter.updateValue(primaryKeyField.getName(), primaryKeyField.getDef());

		return encounter;
	}

	/**
	 * Handed each document a {@link Index#scanDocuments scan} reads, as it is
	 * read.
	 */
	@FunctionalInterface
	public interface DocumentReceiver {
		/**
		 * Take one document. Throwing stops the scan, which hands the failure
		 * back to whoever asked for it.
		 *
		 * @param document
		 * @throws IOException
		 */
		void accept(Document document) throws IOException;
	}

	/**
	 * Put a walk over the primary keys on the first key a scan is to read.
	 *
	 * @param keys
	 * @param from
	 *   the key term the scan carries on after, or {@code null} to start at
	 *   the first
	 * @return
	 *   whether there is a key to read, which is {@code false} for an empty
	 *   index and for a scan that carried on past the last key
	 */
	private static boolean seek(TermsEnum keys, BytesRef from) throws IOException {
		if(from == null) {
			return keys.next() != null;
		}

		/*
		 * A key that is there is stepped past, as it was read by the call that
		 * ended on it; a key that is not leaves the walk on the one that would
		 * have followed it, which is where a scan carrying on from a document
		 * that has since been removed belongs.
		 */
		return switch(keys.seekCeil(from)) {
			case END -> false;
			case FOUND -> keys.next() != null;
			case NOT_FOUND -> true;
		};
	}

	/**
	 * What {@link #documentOf} answers for a key nothing is indexed under any
	 * more.
	 */
	private static final int NO_DOCUMENT = -1;

	/**
	 * Get the document a primary key names, from everything the key is written
	 * on.
	 *
	 * <p>A key is written on more than the document itself. The values of its
	 * object fields carry it too, as they are Lucene documents of their own in
	 * the same block; and a version of the document that was replaced or
	 * removed keeps it until a merge drops the segment it sits in. Of all of
	 * them only one block is live - replacing a document removes the whole of
	 * the previous one - and a block is written with its document last, so the
	 * highest live one is the document.
	 */
	private static int documentOf(PostingsEnum postings, Bits liveDocs) throws IOException {
		var found = NO_DOCUMENT;

		for(
			var doc = postings.nextDoc();
			doc != DocIdSetIterator.NO_MORE_DOCS;
			doc = postings.nextDoc()
		) {
			if(liveDocs == null || liveDocs.get(doc)) {
				found = doc;
			}
		}

		return found;
	}

	/**
	 * Search this index.
	 *
	 * Searching runs against the state this node has, which for a node that is
	 * not the indexer is whatever it last pulled. It never waits for a pull or
	 * for changes that have not been committed yet, so a search answers from
	 * what is there rather than blocking until it is current.
	 *
	 * @param request
	 *   what to look for, how to order it and how much to bring back
	 * @return
	 *   what was found, never {@code null}
	 * @throws IOException
	 */
	public SearchResult search(SearchRequest request) throws IOException {
		return search(request, null);
	}

	/**
	 * Version of the search settings whose skipped entries were last logged,
	 * so a gap between the settings and this generation is said once per
	 * version rather than once per search.
	 */
	private volatile String settingsVersionWarned;

	/**
	 * Compile the ranking of the search settings against this generation, or
	 * {@code null} when there is none to put in force.
	 */
	private RankingOverride compileRankingOverride(SearchSettings.Snapshot settings) {
		if(settings == null || settings.ranking() == null) {
			return null;
		}

		var override = schema.compileRankingOverride(settings.ranking());

		if(override.skippedFields().notEmpty()
			&& !settings.version().equals(settingsVersionWarned)) {
			settingsVersionWarned = settings.version();

			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", override.skippedFields().makeString(", "))
				.log(
					"The search settings rank by fields this generation cannot"
						+ " answer for; skipping those entries"
				);
		}

		return override;
	}

	/**
	 * Validate a ranking arriving as search settings against this generation.
	 * What passes here can still be skipped by a later generation - see
	 * {@link IndexSchema#compileRankingOverride} - so this is the check for
	 * storing settings, not for searching with them.
	 *
	 * @param ranking
	 * @param location
	 *   where the ranking sits in what the caller is validating
	 * @return
	 *   what stops the ranking, empty when this generation answers for all of
	 *   it
	 */
	public ListIterable<ErrorMessage> validateSearchSettings(
		RankingConfig ranking,
		ObjectLocation location
	) {
		return schema.validateRankingConfig(ranking, location);
	}

	/**
	 * Validate synonym sets arriving as search settings against this
	 * generation. What passes here can still be skipped by a later generation -
	 * see {@link SynonymOverlay#compile} - so this is the check for storing
	 * settings, not for searching with them.
	 *
	 * @param synonyms
	 *   the sets as they would be stored, by name
	 * @param location
	 *   where the sets sit in what the caller is validating
	 * @return
	 *   what stops the sets, empty when this generation answers for all of them
	 */
	public ListIterable<ErrorMessage> validateSearchSettings(
		Map<String, QuerySynonyms> synonyms,
		ObjectLocation location
	) {
		return SynonymOverlay.validate(synonyms, schema, location);
	}

	/**
	 * The overlay last compiled, and what it was compiled from. Building the
	 * automaton of a set walks every rule of it through the analyzer of every
	 * field it applies to, which is work a search should do once for a version
	 * of the settings rather than once each.
	 */
	private record CompiledSynonyms(
		String settingsVersion,
		String definitionVersion,
		SynonymOverlay overlay
	) {
	}

	private volatile CompiledSynonyms compiledSynonyms;

	/**
	 * Compile the synonym sets of the search settings against this generation.
	 */
	private SynonymOverlay compileSynonymOverlay(SearchSettings.Snapshot settings) {
		if(settings == null || settings.synonyms().isEmpty()) {
			return SynonymOverlay.none();
		}

		var compiled = compiledSynonyms;
		if(compiled != null
			&& compiled.settingsVersion().equals(settings.version())
			&& compiled.definitionVersion().equals(definitionVersion)) {
			return compiled.overlay();
		}

		var overlay = SynonymOverlay.compile(settings.synonyms(), schema);
		compiledSynonyms = new CompiledSynonyms(
			settings.version(),
			definitionVersion,
			overlay
		);

		if(overlay.skippedFields().notEmpty()) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", overlay.skippedFields().makeString(", "))
				.log(
					"The search settings widen fields this generation cannot"
						+ " answer for; leaving those fields as they are"
				);
		}

		return overlay;
	}

	/**
	 * Validate the word lists of search settings that are matched as they are
	 * spelled against this generation. What passes here can still be skipped by
	 * a later generation - see {@link TypoExclusions#compile} - so this is the
	 * check for storing settings, not for searching with them.
	 *
	 * @param typoExclusions
	 *   the lists as they would be stored, by name
	 * @param location
	 *   where the lists sit in what the caller is validating
	 * @return
	 *   what stops the lists, empty when this generation answers for all of
	 *   them
	 */
	public ListIterable<ErrorMessage> validateTypoExclusions(
		Map<String, QueryTypoExclusions> typoExclusions,
		ObjectLocation location
	) {
		return TypoExclusions.validate(typoExclusions, schema, location);
	}

	/**
	 * The exclusions last compiled, and what they were compiled from. Reading a
	 * word list walks every word of it through the analyzer of every field it
	 * covers, which is work a search should do once for a version of the
	 * settings rather than once each.
	 */
	private record CompiledTypoExclusions(
		String settingsVersion,
		String definitionVersion,
		TypoExclusions exclusions
	) {
	}

	private volatile CompiledTypoExclusions compiledTypoExclusions;

	/**
	 * Compile the word lists of the search settings against this generation.
	 */
	private TypoExclusions compileTypoExclusions(SearchSettings.Snapshot settings) {
		if(settings == null || settings.typoExclusions().isEmpty()) {
			return TypoExclusions.none();
		}

		var compiled = compiledTypoExclusions;
		if(compiled != null
			&& compiled.settingsVersion().equals(settings.version())
			&& compiled.definitionVersion().equals(definitionVersion)) {
			return compiled.exclusions();
		}

		var exclusions = TypoExclusions.compile(settings.typoExclusions(), schema);
		compiledTypoExclusions = new CompiledTypoExclusions(
			settings.version(),
			definitionVersion,
			exclusions
		);

		if(exclusions.skippedFields().notEmpty()) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", exclusions.skippedFields().makeString(", "))
				.log(
					"The search settings match words as they are spelled in fields"
						+ " this generation cannot answer for; forgiving mistakes"
						+ " in those fields as the definition says"
				);
		}

		return exclusions;
	}

	/**
	 * Validate the field settings of search settings against this generation.
	 * What passes here can still be skipped by a later generation - see
	 * {@link ValueDictionaries#compile} - so this is the check for storing
	 * settings, not for searching with them.
	 *
	 * @param fields
	 *   the settings as they would be stored, by field name
	 * @param location
	 *   where the settings sit in what the caller is validating
	 * @return
	 *   what stops the settings, empty when this generation answers for all of
	 *   them
	 */
	public ListIterable<ErrorMessage> validateFieldSettings(
		Map<String, FieldSettings> fields,
		ObjectLocation location
	) {
		return ValueDictionaries.validate(fields, schema, location)
			.toList()
			.withAll(DeclaredValues.validate(fields, schema, location))
			.withAll(SuggestFields.validate(fields, schema, location));
	}

	/**
	 * The suggested fields last compiled, and what they were compiled from.
	 */
	private record CompiledSuggestFields(
		String settingsVersion,
		String definitionVersion,
		SuggestFields fields
	) {
	}

	private volatile CompiledSuggestFields compiledSuggestFields;

	/**
	 * Compile the field settings of the search settings against this
	 * generation, into the fields whose values are suggested while a search
	 * is typed.
	 */
	private SuggestFields compileSuggestFields(SearchSettings.Snapshot settings) {
		if(settings == null || settings.fields().isEmpty()) {
			return SuggestFields.none();
		}

		var compiled = compiledSuggestFields;
		if(compiled != null
			&& compiled.settingsVersion().equals(settings.version())
			&& compiled.definitionVersion().equals(definitionVersion)) {
			return compiled.fields();
		}

		var fields = SuggestFields.compile(settings.fields(), schema);
		compiledSuggestFields = new CompiledSuggestFields(
			settings.version(),
			definitionVersion,
			fields
		);

		if(fields.skippedFields().notEmpty()) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", fields.skippedFields().makeString(", "))
				.log(
					"The search settings suggest the values of fields this generation"
						+ " cannot answer for; suggesting nothing from them"
				);
		}

		return fields;
	}

	/**
	 * Suggest what to search for from the text typed so far, out of the
	 * values of the fields the search settings opt in - see
	 * {@link SuggestFields}.
	 *
	 * <p>Runs the search that finds the values, see {@link Suggestions}, under
	 * the {@link SearchDeadline} of the calling thread the way
	 * {@link #search} does. An index whose settings suggest no field answers
	 * nothing rather than failing, since the settings can change without the
	 * caller knowing.
	 *
	 * @param request
	 * @param settings
	 *   the search settings of the index, or {@code null} to suggest nothing
	 * @return
	 *   what was found, never {@code null}
	 * @throws IOException
	 * @throws IndexClosedException
	 *   if the index was closed
	 * @throws IndexQueryException
	 *   if the locale of the request is one this build has no rules for
	 */
	public SuggestResult suggest(SuggestRequest request, SearchSettings.Snapshot settings)
		throws IOException
	{
		var fields = compileSuggestFields(settings);
		if(fields.isEmpty()) {
			return SuggestResult.empty();
		}

		var exact = Suggestions.candidatesOf(
			search(Suggestions.searchFor(request, fields, 0), settings),
			fields,
			false
		);

		ListIterable<Suggestions.Candidate> near = null;
		if(exact.size() < request.limit()
			&& request.typos()
			&& Suggestions.longEnoughForTypos(request.text())) {
			near = Suggestions.candidatesOf(
				search(Suggestions.searchFor(request, fields, 1), settings),
				fields,
				true
			);
		}

		var picked = Suggestions.pick(exact, near, request.limit());
		if(picked.isEmpty()) {
			return SuggestResult.empty();
		}

		/*
		 * The mark of what was typed is read by folding the way the facet
		 * folded, in the locale of the request, so it can not disagree with
		 * what the facet matched.
		 */
		var compiler = new QueryCompiler(schema, request.locale(), nestedParents, caches.automata());
		var suggestions = Suggestions.collector(picked.size());
		for(var candidate : picked) {
			var counter = compiler.facetCounter(candidate.field());
			var strings = counter instanceof FacetCounter.Strings s ? s : null;
			suggestions.add(Suggestions.toSuggestion(
				candidate,
				strings == null ? null : strings.normalizer(),
				strings == null ? null : strings.field(),
				request.text()
			));
		}

		return new SuggestResult(suggestions.toImmutable());
	}

	/**
	 * The dictionaries last compiled, and what they were compiled from.
	 */
	private record CompiledValueDictionaries(
		String settingsVersion,
		String definitionVersion,
		ValueDictionaries dictionaries
	) {
	}

	private volatile CompiledValueDictionaries compiledValueDictionaries;

	/**
	 * Compile the field settings of the search settings against this
	 * generation, into the fields whose values a search reads out of its text.
	 */
	private ValueDictionaries compileValueDictionaries(SearchSettings.Snapshot settings) {
		if(settings == null || settings.fields().isEmpty()) {
			return ValueDictionaries.none();
		}

		var compiled = compiledValueDictionaries;
		if(compiled != null
			&& compiled.settingsVersion().equals(settings.version())
			&& compiled.definitionVersion().equals(definitionVersion)) {
			return compiled.dictionaries();
		}

		var dictionaries = ValueDictionaries.compile(settings.fields(), schema);
		compiledValueDictionaries = new CompiledValueDictionaries(
			settings.version(),
			definitionVersion,
			dictionaries
		);

		if(dictionaries.skippedFields().notEmpty()) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", dictionaries.skippedFields().makeString(", "))
				.log(
					"The search settings read the values of fields this generation"
						+ " cannot answer for; searching for the words as text"
				);
		}

		return dictionaries;
	}

	/**
	 * The declared values last compiled, and what they were compiled from.
	 */
	private record CompiledDeclaredValues(
		String settingsVersion,
		String definitionVersion,
		DeclaredValues declared
	) {
	}

	private volatile CompiledDeclaredValues compiledDeclaredValues;

	/**
	 * Compile the field settings of the search settings against this
	 * generation, into the values the settings declare an order and labels
	 * for.
	 */
	private DeclaredValues compileDeclaredValues(SearchSettings.Snapshot settings) {
		if(settings == null || settings.fields().isEmpty()) {
			return DeclaredValues.none();
		}

		var compiled = compiledDeclaredValues;
		if(compiled != null
			&& compiled.settingsVersion().equals(settings.version())
			&& compiled.definitionVersion().equals(definitionVersion)) {
			return compiled.declared();
		}

		var declared = DeclaredValues.compile(settings.fields(), schema);
		compiledDeclaredValues = new CompiledDeclaredValues(
			settings.version(),
			definitionVersion,
			declared
		);

		if(declared.skippedFields().notEmpty()) {
			logger.atWarn()
				.addKeyValue("index", id)
				.addKeyValue("fields", declared.skippedFields().makeString(", "))
				.log(
					"The search settings declare values of fields this generation"
						+ " cannot answer for; answering those facets without them"
				);
		}

		return declared;
	}

	/**
	 * Search this index with its search settings in force.
	 *
	 * <p>The settings belong to the index name while this instance is one
	 * generation, so their ranking is compiled against this generation's schema
	 * as the search runs - an entry naming a field this generation does not
	 * have is skipped rather than failing the search, and logged once per
	 * version of the settings rather than once per search.
	 *
	 * <p>Collecting stops when the {@link SearchDeadline} of the calling thread
	 * runs out, and what was collected until then is returned as a result of
	 * its own. A caller that opened a budget asks the scope whether it ran out
	 * before it uses the result.
	 *
	 * @param request
	 *   what to look for, how to order it and how much to bring back
	 * @param settings
	 *   the search settings of the index, or {@code null} to search with the
	 *   definition alone
	 * @return
	 *   what was found, never {@code null}
	 * @throws IOException
	 */
	public SearchResult search(SearchRequest request, SearchSettings.Snapshot settings)
		throws IOException
	{
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			try(var handle = searcherManager.acquire()) {
				var searcher = handle.getSearcher();

				/*
				 * The locale of the search decides which variant of a locale
				 * specific field is searched and sorted by. Asking for one
				 * this build has no rules for is refused rather than answered
				 * from the wrong variant.
				 */
				if(request.locale() != null && Locales.resolve(request.locale()).isEmpty()) {
					throw new IndexQueryException(
						ERROR_UNSUPPORTED_SEARCH_LOCALE,
						"locale", request.locale()
					);
				}

				var compiler = new QueryCompiler(
					schema,
					request.locale(),
					nestedParents,
					compileRankingOverride(settings),
					compileSynonymOverlay(settings),
					compileTypoExclusions(settings),
					caches.automata()
				);
				var settingsVersion = settings == null ? null : settings.version();
				var declared = compileDeclaredValues(settings);

				/*
				 * Read before anything is compiled, so the filters the text
				 * holds are part of the search everything below runs: the
				 * facets, the total, and relaxing count the filter the same
				 * way they would one the caller wrote.
				 */
				var interpreted = interpret(request, settings, declared, compiler, searcher);
				if(interpreted != null) {
					request = request.withQuery(interpreted.query());
				}

				var searched = request.query().newWithAll(request.filters());

				/*
				 * What a hit stands for is resolved before anything runs, so a
				 * field that can not answer as hits is refused however many
				 * results the search would have brought back.
				 */
				var hitsPath = request.hits() == null ? null : request.hits().path();

				/*
				 * A page that expands only some of its documents holds hits of
				 * both kinds, and every question below that reads one hit at a
				 * time has to ask which kind it has.
				 */
				var mixed = hitsPath != null && !request.hits().isEveryDocument();
				if(hitsPath != null) {
					compiler.hitsObjectField(hitsPath);
					valueFieldsReturnable(hitsPath, request.hits().fields());
				}

				var assembled = assemble(compiler, request, searched);
				var query = assembled.hits();

				/*
				 * Ordering by a value inside an object reads which values a
				 * document may be ordered by off the clauses of the search, so
				 * the order is decided by the same values the search matched.
				 * Hits that are the values themselves are ordered by their own
				 * fields instead, and a page holding both kinds by score alone.
				 */
				Sort sort;
				if(hitsPath == null) {
					sort = compiler.compileSort(request.sort(), searched);
				} else if(mixed) {
					sort = compiler.compileMixedSort(request.sort(), hitsPath);
				} else {
					sort = compiler.compileChildSort(request.sort(), hitsPath);
				}

				/*
				 * Resolved before anything runs, so a field that can not be
				 * highlighted is refused however many results the search brings
				 * back. On a value page the fields are resolved inside the
				 * path: each hit carries fragments of its own value.
				 */
				var highlightTargets = Lists.mutable.<Highlighter.Target>empty();
				for(var pair : request.highlight().keyValuesView()) {
					highlightTargets.add(new Highlighter.Target(
						pair.getOne(),
						hitsPath == null
							? compiler.highlightField(pair.getOne())
							: compiler.highlightValueField(hitsPath, pair.getOne()),
						pair.getTwo()
					));
				}

				/*
				 * Resolved for the same reason the highlights are - a field
				 * that can not answer which of its values matched is refused
				 * however many results the search brings back.
				 */
				for(var pair : request.matched().keyValuesView()) {
					compiler.objectField(pair.getOne());
					valueFieldsReturnable(pair.getOne(), pair.getTwo().fields());
				}

				/*
				 * What the search lets go of rather than come back empty, filled
				 * in below by whichever of the two paths found nothing. The
				 * request is replaced by the relaxed one as soon as that
				 * happens, so the facets, the total and the highlights all
				 * describe the search the hits actually came from.
				 */
				SearchResult.Relaxed relaxed = null;

				/*
				 * Lucene is asked for everything up to the end of the page, as
				 * ranking the results is what decides which of them the page holds.
				 */
				var wanted = (int) Math.min(
					(long) request.offset() + request.limit(),
					Integer.MAX_VALUE
				);

				/*
				 * A second pass reorders its window from the first result, so
				 * the whole window is ranked however few of it the page shows.
				 * The request has already been refused if the page reaches past
				 * it, which is what keeps this from shrinking `wanted`.
				 */
				var rescore = rescoring(request);
				if(rescore != null && wanted > 0) {
					wanted = rescore.window();
				}

				if(wanted == 0) {
					/*
					 * Nothing to rank and nothing to read. A search with a limit
					 * of zero and facets is how a filtering UI refreshes its
					 * counts without fetching hits, and counting those collects
					 * every match anyway - so that collection is made here and
					 * doubles as the exact total. Without facets, counting alone
					 * is the cheapest way to answer. Either number is also what
					 * says whether anything was found at all.
					 */
					var withFacets = !request.facets().isEmpty();
					List<FacetsCollector.MatchingDocs> matches = null;
					Faceted counted = null;

					long count;
					if(withFacets && searched.isEmpty() && !mixed) {
						/*
						 * Nothing narrows the search, so its facets and total
						 * are the ones counting keeps per reader - collecting
						 * the matches here would pay for what those answers
						 * exist to avoid.
						 */
						counted = countFacets(
							searcher, compiler, request, settingsVersion, declared, searched, assembled, null
						);
						count = counted.total();
					} else if(withFacets && !mixed) {
						matches = collect(searcher, query);
						count = matchCount(matches);
					} else {
						/*
						 * A mixed search counts its hits here whatever it asks
						 * for besides: the collection its facets need is of
						 * documents, and this number is of hits.
						 */
						count = searcher.count(query);
					}

					if(count == 0) {
						var outcome = relax(searcher, compiler, request);
						if(outcome != null) {
							request = request.withQuery(outcome.query());
							relaxed = outcome.relaxed();
							searched = request.query().newWithAll(request.filters());
							assembled = assemble(compiler, request, searched);
							query = assembled.hits();

							if(withFacets && !mixed) {
								matches = collect(searcher, query);
								count = matchCount(matches);
							} else {
								count = searcher.count(query);
							}
						}
					}

					if(withFacets && counted == null) {
						counted = countFacets(
							searcher, compiler, request, settingsVersion, declared, searched, assembled, matches
						);
					}

					return new SearchResult(
						Lists.immutable.empty(),
						new SearchResult.Total(
							counted == null || mixed ? count : counted.total(),
							true
						),
						mixed
							? new SearchResult.Total(
								counted == null
									? searcher.count(assembled.documents())
									: counted.total(),
								true
							)
							: null,
						counted == null ? null : counted.counts(),
						relaxed,
						interpreted == null ? null : interpreted.interpreted()
					);
				}

				var ranked = ranked(compiler, request, assembled, searched);

				/*
				 * Continuing from a key hands Lucene the position instead of
				 * ranking everything up to it, which is what keeps moving
				 * through results the same cost at any depth. Going backwards
				 * runs the mirror image of the sort, so the results are the
				 * ones just before the position - walked away from it, and
				 * turned back around below.
				 */
				var backwards = request.before() != null;
				var position = backwards ? request.before() : request.after();

				var window = rank(
					searcher,
					compiler,
					ranked,
					rescore,
					sort,
					wanted,
					position,
					backwards
				);
				var topDocs = window.topDocs();

				/*
				 * Nothing was found, so the search is run again with a word let
				 * go of. Continuing from a key is no reason to skip it: the
				 * count is of the whole search rather than of what follows the
				 * key, and the same text over the same index lets go of the same
				 * words, so page two of a relaxed search relaxes the same way
				 * page one did.
				 */
				if(topDocs.totalHits.value() == 0) {
					var outcome = relax(searcher, compiler, request);
					if(outcome != null) {
						request = request.withQuery(outcome.query());
						relaxed = outcome.relaxed();

						searched = request.query().newWithAll(request.filters());
						assembled = assemble(compiler, request, searched);
						query = assembled.hits();
						ranked = ranked(compiler, request, assembled, searched);

						window = rank(
							searcher,
							compiler,
							ranked,
							rescore,
							sort,
							wanted,
							position,
							backwards
						);
						topDocs = window.topDocs();
					}
				}

				/*
				 * Counted from the query the hits came from, so a relaxed search
				 * does not offer filters for a set of documents it is not
				 * showing. Counting collects every match, so it also knows the
				 * exact total. Collected on a pass of its own rather than while
				 * the page was ranked: a collector that has to see every match
				 * would keep the ranking from ending early and force a score for
				 * every document, which measures slower than the extra pass -
				 * see FacetBenchmark before reshaping this.
				 */
				var faceted = request.facets().isEmpty()
					? null
					: countFacets(
						searcher, compiler, request, settingsVersion, declared, searched, assembled, null
					);

				var reader = DocumentReader.inLocale(
					schema,
					request.fields(),
					request.locale()
				);
				var names = reader.namesOf();
				var primaryKey = schema.getPrimaryKey();

				if(!highlightTargets.isEmpty() && hitsPath == null && names != null) {
					/*
					 * The text a fragment is cut out of is a stored field of
					 * the same document the hit is built from, so it is read
					 * with the rest of the page rather than on a pass of its
					 * own. On a value page the text sits in the values' own
					 * documents instead, which are read below whatever is
					 * loaded here.
					 */
					for(var target : highlightTargets) {
						names.add(Highlighter.storedField(target.luceneField()));
					}
				}

				if(request.matched().notEmpty() && names != null) {
					/*
					 * The matched values are read out of the copy of the
					 * document, whether or not `fields` needs it - which is
					 * what answers them even when the path itself was not
					 * asked back.
					 */
					names.add(FieldNames.SOURCE);
				}

				if(hitsPath != null && names != null) {
					/*
					 * The value each hit stands for is read out of the copy of
					 * the document holding it, whether or not `fields` asked
					 * the path back.
					 */
					names.add(FieldNames.SOURCE);
				}

				/*
				 * Where the page ends among what was ranked. A second pass
				 * ranks its whole window so that it reorders from the first
				 * result, which leaves results ranked that the page does not
				 * show.
				 */
				var pageEnd = (int) Math.min(
					topDocs.scoreDocs.length,
					(long) request.offset() + request.limit()
				);

				var docIds = new int[Math.max(0, pageEnd - request.offset())];
				for(var i = 0; i < docIds.length; i++) {
					docIds[i] = topDocs.scoreDocs[request.offset() + i].doc;
				}

				/*
				 * A hit standing for a value is materialized from the document
				 * above it: where each value of the page sits is worked out in
				 * one pass, and the stored fields read are those of the
				 * documents rather than of the values, which carry none.
				 */
				IntObjectMap<MatchedChildren.Location> locations = null;
				var stored = docIds;
				if(hitsPath != null) {
					locations = MatchedChildren.locate(searcher, nestedParents, hitsPath, docIds);

					/*
					 * A hit that was located is a value and is read from the
					 * document above it; one that was not is a document and is
					 * read from itself.
					 */
					var parents = IntSets.mutable.empty();
					for(var docId : docIds) {
						var location = locations.get(docId);
						parents.add(location == null ? docId : location.parent());
					}

					stored = parents.toArray();
				}

				var page = readStored(searcher, stored, names);

				/*
				 * Without copies of the documents, the values of nested lists
				 * live in documents of their own. Read here for whatever needs
				 * them: the fields being answered and the matched values being
				 * reported.
				 */
				IntObjectMap<MapIterable<String, ListIterable<org.apache.lucene.document.Document>>> children = null;
				if(!schema.isSourceStored()) {
					var matchedBlocks = request.matched().keysView()
						.select(path -> schema.getNestedFields(path)
							.anySatisfy(Field::isStored))
						.toSet();

					if(reader.needsChildren() || matchedBlocks.notEmpty()) {
						children = readChildren(
							searcher,
							stored,
							path -> reader.wantsChildren(path) || matchedBlocks.contains(path)
						);
					}
				}

				/*
				 * The documents of the hits standing for values, holding what
				 * only they can hold: the value's stored fields when the index
				 * keeps no copies, and the text highlighting cuts fragments
				 * from either way.
				 */
				IntObjectMap<org.apache.lucene.document.Document> valueDocs = null;
				if(hitsPath != null
					&& (!highlightTargets.isEmpty()
						|| (!schema.isSourceStored()
							&& schema.getNestedFields(hitsPath).anySatisfy(Field::isStored)))) {
					valueDocs = readValueDocuments(searcher, locations, docIds);
				}

				ListIterable<ImmutableMap<String, ImmutableList<String>>> highlights = null;
				if(!highlightTargets.isEmpty()) {
					highlights = highlight(
						searcher,
						compiler,
						highlightTargets,
						request,
						hitsPath,
						docIds,
						hitsPath == null ? page : valueDocs
					);
				}

				/*
				 * Which values of each asked-about object field matched, found
				 * for the whole page at once - and off the settled clauses, so
				 * a relaxed search reports the values its hits actually came
				 * from.
				 */
				MapIterable<String, MatchedPath> matchedPaths = null;
				if(request.matched().notEmpty()) {
					var found = Maps.mutable.<String, MatchedPath>empty();
					for(var pair : request.matched().keyValuesView()) {
						var path = pair.getOne();
						var options = pair.getTwo();
						var valueScores = compiler.matchedValuesScore(path, searched);
						found.put(path, new MatchedPath(
							MatchedChildren.find(
								searcher,
								compiler.compileMatchedValues(path, searched, valueScores),
								valueScores,
								nestedParents,
								path,
								docIds
							),
							valueScores,
							options.fields().isEmpty()
								? null
								: options.fields().collect(
									name -> name.substring(path.length() + 1)
								)
						));
					}

					matchedPaths = found;
				}

				/*
				 * The copy holds a deep path's values inside the field at the
				 * root of its object chain, so that is the field to keep
				 * readable.
				 */
				var matchedNames = request.matched().keysView()
					.collect(path -> schema.getFlattenedObjectOf(path).orElse(path))
					.toSet();

				var hits = Lists.mutable.<SearchResult.Hit>empty();
				if(hitsPath != null) {
					/*
					 * Several hits can stand for values of one document, so the
					 * copy is decoded once per document of the page rather than
					 * once per hit.
					 */
					var decoded = IntObjectMaps.mutable.<DocumentReader.WithSource>empty();
					var alsoDecode = Sets.immutable.of(
						schema.getFlattenedObjectOf(hitsPath).orElse(hitsPath)
					);

					/*
					 * The request names fields by their dotted paths; cut()
					 * keeps by the name a field has inside the value.
					 */
					var inside = request.hits().fields().isEmpty()
						? null
						: request.hits().fields().collect(
							name -> name.substring(hitsPath.length() + 1)
						);

					var hitsKey = schema.getField(hitsPath)
						.map(Field::getObjectKey)
						.orElse(null);

					for(var i = request.offset(); i < pageEnd; i++) {
						var scoreDoc = topDocs.scoreDocs[i];
						var location = locations.get(scoreDoc.doc);

						if(location == null) {
							/*
							 * A document the search was told not to expand,
							 * answering as itself among the values of the ones
							 * it was.
							 */
							var itself = reader.read(
								page.get(scoreDoc.doc),
								children == null ? null : children.get(scoreDoc.doc)
							);
							hits.add(
								new SearchResult.Hit(
									primaryKey.map(field -> itself.get(field.getName())).orElse(null),
									Float.isNaN(scoreDoc.score) ? 0f : scoreDoc.score,
									itself,
									SortKeys.keyOf(scoreDoc, backwards),
									/*
									 * The highlighted fields are inside the
									 * path, and a document answering as itself
									 * holds no value of it - the entry is
									 * empty rather than absent, so one page
									 * reads uniformly.
									 */
									highlights == null
										? null
										: highlights.get(i - request.offset()),
									null
								)
							);
							continue;
						}

						var withSource = decoded.get(location.parent());
						if(withSource == null) {
							withSource = reader.readWithSource(
								page.get(location.parent()),
								alsoDecode,
								children == null ? null : children.get(location.parent())
							);
							decoded.put(location.parent(), withSource);
						}

						var document = withSource.document();

						/*
						 * The block and the copy hold the values in the order
						 * the document gave them, so the position found among
						 * the children is the position in the copy. A value
						 * that is not there was indexed before a copy was
						 * kept, and is left out the way a whole missing copy
						 * is - the hit still answers its document and its
						 * position.
						 */
						Document value = null;
						String valueKey = null;
						if(withSource.source() != null) {
							var all = valuesAt(withSource.source(), hitsPath);
							if(location.ordinal() < all.size()
								&& all.get(location.ordinal()) instanceof Document valueDoc) {
								/*
								 * Read before cutting, so that a search asking
								 * for some of the fields inside still gets the
								 * key - it says which value the hit is, not
								 * what the hit shows.
								 */
								if(hitsKey != null) {
									var reads = valueDoc.get(hitsKey);
									valueKey = reads == null ? null : String.valueOf(reads);
								}

								value = inside == null
									? valueDoc
									: cut(valueDoc, inside);
							}
						} else if(valueDocs != null) {
							/*
							 * Without a copy the hit's own document is what
							 * holds the value - as far as its stored fields
							 * reach, the way any document reads without one.
							 */
							var valueStored = valueDocs.get(scoreDoc.doc);
							if(valueStored != null) {
								var valueDoc = reader.readNestedValue(hitsPath, valueStored);
								if(hitsKey != null) {
									var reads = valueDoc.get(hitsKey);
									valueKey = reads == null ? null : String.valueOf(reads);
								}

								value = inside == null
									? valueDoc
									: cut(valueDoc, inside);
							}
						}

						hits.add(
							new SearchResult.Hit(
								primaryKey.map(field -> document.get(field.getName())).orElse(null),
								location.ordinal(),
								valueKey,
								Float.isNaN(scoreDoc.score) ? 0f : scoreDoc.score,
								document,
								value,
								SortKeys.keyOf(scoreDoc, backwards),
								highlights == null
									? null
									: highlights.get(i - request.offset()),
								null
							)
						);
					}
				} else {
					for(var i = request.offset(); i < pageEnd; i++) {
						var scoreDoc = topDocs.scoreDocs[i];

						Document document;
						ImmutableMap<String, SearchResult.Matched> matched = null;
						if(matchedPaths == null) {
							document = reader.read(
								page.get(scoreDoc.doc),
								children == null ? null : children.get(scoreDoc.doc)
							);
						} else {
							var withSource = reader.readWithSource(
								page.get(scoreDoc.doc),
								matchedNames,
								children == null ? null : children.get(scoreDoc.doc)
							);
							document = withSource.document();
							matched = matchedOf(
								request,
								matchedPaths,
								scoreDoc.doc,
								withSource.source(),
								reader,
								children == null ? null : children.get(scoreDoc.doc)
							);
						}

						hits.add(
							new SearchResult.Hit(
								primaryKey.map(field -> document.get(field.getName())).orElse(null),
								/*
								 * Ordering by a field with nothing in the query
								 * to score leaves Lucene with no score to
								 * report, which is no score rather than an
								 * unusable number.
								 */
								Float.isNaN(scoreDoc.score) ? 0f : scoreDoc.score,
								document,
								SortKeys.keyOf(scoreDoc, backwards),
								highlights == null
									? null
									: highlights.get(i - request.offset()),
								matched
							)
						);
					}
				}

				if(backwards) {
					// Walked away from the position, read toward it
					hits.reverseThis();
				}

				var total = new SearchResult.Total(
					topDocs.totalHits.value(),
					topDocs.totalHits.relation() == TotalHits.Relation.EQUAL_TO
				);

				/*
				 * Lucene stops counting once it knows there are more matches
				 * than were asked for, so an exact total that was not reached
				 * on the way is counted on its own - unless the facets already
				 * collected every match, in which case their count is the
				 * whole number for free. What a mixed search counted for its
				 * facets is a number of documents and answers below instead:
				 * the total is of hits, which is the unit the page moves in.
				 */
				if(faceted != null && !mixed) {
					total = new SearchResult.Total(faceted.total(), true);
				} else if(request.total() == SearchRequest.Total.EXACT && !total.exact()) {
					total = new SearchResult.Total(searcher.count(query), true);
				}

				/*
				 * How many documents a mixed page's hits came from, which its
				 * facets are counted in and its total is not. Free where the
				 * facets already collected every document, and a count of the
				 * query already in hand otherwise.
				 */
				SearchResult.Total documents = null;
				if(mixed) {
					documents = new SearchResult.Total(
						faceted == null
							? searcher.count(assembled.documents())
							: faceted.total(),
						true
					);
				}

				return new SearchResult(
					hits.toImmutable(),
					total,
					documents,
					faceted == null ? null : faceted.counts(),
					relaxed,
					interpreted == null ? null : interpreted.interpreted(),
					window.end(),
					/*
					 * What ranked the page is what says the score means
					 * something: a clause that scores, a signal that multiplied
					 * it, or a second pass that scored the window again.
					 */
					ranked.scores() || rescore != null
				);
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Get how one hit scores under a search.
	 *
	 * <p>The search is compiled the way {@link #search} compiles it - the same
	 * clauses, locale and ranking, and relaxed the same way when it matches
	 * nothing - so the score reported here is the score a search reports for
	 * the hit.
	 *
	 * <p>Paging, sorting, facets, highlights and {@code matched} are not read.
	 * A search ordered by a field is still scored, and the score is what this
	 * answers for.
	 *
	 * <p>A hit the search does not match is explained rather than refused, with
	 * the clauses that ruled it out marked as not matching.
	 *
	 * <p>The {@link SearchDeadline} of the calling thread bounds this the way
	 * it bounds a search.
	 *
	 * @param request
	 * @param primaryKey
	 *   the key of the document, as the type of the key field holds it
	 * @param valueIndex
	 *   which value of the request's {@code hits} path to explain, counted the
	 *   way a hit reports its position. Read only where the document answers
	 *   with its values - never for a search whose hits are documents, and
	 *   never for a document the request's {@code when} leaves as a hit of its
	 *   own, which is explained as the document it answers as
	 * @param settings
	 *   the search settings of the index, or {@code null} to explain under the
	 *   definition alone
	 * @return
	 *   never {@code null}
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition of the index declares no primary key
	 * @throws IndexExplainTargetNotFoundException
	 *   if no document is indexed under the key, or the document holds no value
	 *   of the path at the position
	 * @throws IndexQueryException
	 *   with {@code search:locale_unsupported} if the search asks for a
	 *   locale this build has no rules for
	 * @throws IOException
	 */
	public SearchExplanation explain(
		SearchRequest request,
		Object primaryKey,
		int valueIndex,
		SearchSettings.Snapshot settings
	) throws IOException {
		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				throw new IndexClosedException(id);
			}

			try(var handle = searcherManager.acquire()) {
				/*
				 * Over the same reader as a search, with the query cache off. A
				 * weight that does not score is handed to the cache, whose
				 * explanation is the query's own toString and nothing below it -
				 * which loses every clause a filter was compiled from. Explaining
				 * visits one document, so there is nothing for a cache to save.
				 */
				var searcher = newSearcher(handle.getSearcher().getIndexReader());
				searcher.setQueryCache(null);

				if(request.locale() != null && Locales.resolve(request.locale()).isEmpty()) {
					throw new IndexQueryException(
						ERROR_UNSUPPORTED_SEARCH_LOCALE,
						"locale", request.locale()
					);
				}

				var compiler = new QueryCompiler(
					schema,
					request.locale(),
					nestedParents,
					compileRankingOverride(settings),
					compileSynonymOverlay(settings),
					compileTypoExclusions(settings),
					caches.automata()
				);

				/*
				 * Read the same way a search reads, so what is explained is the
				 * search that would have run, filters read out of the text
				 * and all.
				 */
				var interpreted = interpret(
					request, settings, compileDeclaredValues(settings), compiler, searcher
				);
				if(interpreted != null) {
					request = request.withQuery(interpreted.query());
				}

				compiler.markClauses(request.query(), request.filters());

				var searched = request.query().newWithAll(request.filters());

				var hitsPath = request.hits() == null ? null : request.hits().path();
				org.apache.lucene.search.Query expands = null;
				if(hitsPath != null) {
					compiler.hitsObjectField(hitsPath);

					if(!request.hits().isEveryDocument()) {
						expands = compiler.compile(request.hits().when());
					}
				}

				var assembled = assemble(compiler, request, searched);
				var ranked = ranked(compiler, request, assembled, searched);

				/*
				 * A search matching nothing lets go of a word and runs again, so
				 * an explanation follows it there rather than describe a search
				 * that answered nobody. Counted on the assembled query rather than
				 * the ranked one, as what ranks a search never changes what it
				 * matches.
				 */
				SearchResult.Relaxed relaxed = null;
				if(searcher.count(assembled.hits()) == 0) {
					var outcome = relax(searcher, compiler, request);
					if(outcome != null) {
						request = request.withQuery(outcome.query());
						relaxed = outcome.relaxed();

						// Relaxing builds clauses of its own, which the marks have
						// to be worked out over before anything is compiled again
						compiler.markClauses(request.query(), request.filters());

						searched = request.query().newWithAll(request.filters());
						assembled = assemble(compiler, request, searched);
						ranked = ranked(compiler, request, assembled, searched);
					}
				}

				var explanation = searcher.explain(
					ranked.query(),
					explained(searcher, primaryKey, hitsPath, expands, valueIndex)
				);

				return new SearchExplanation(
					explanation.isMatch(),
					explanation.isMatch() ? explanation.getValue().floatValue() : 0f,
					Explanations.of(explanation),
					relaxed,
					interpreted == null ? null : interpreted.interpreted()
				);
			}
		} finally {
			syncLock.readLock().unlock();
		}
	}

	/**
	 * Find the Lucene document an explanation is asked about: the document
	 * itself, or one of the values of an object field when the hits of the
	 * search are values.
	 *
	 * @param searcher
	 * @param primaryKey
	 * @param hitsPath
	 *   the object field the hits are values of, or {@code null} when they are
	 *   documents
	 * @param expands
	 *   the compiled condition deciding which documents answer with their
	 *   values, or {@code null} where every document does. A document the
	 *   condition leaves out is a hit standing for itself, and is explained as
	 *   one however the position was given
	 * @param valueIndex
	 *   position of the value among the document's values of the path
	 * @return
	 * @throws IOException
	 */
	private int explained(
		IndexSearcher searcher,
		Object primaryKey,
		String hitsPath,
		org.apache.lucene.search.Query expands,
		int valueIndex
	) throws IOException {
		var primaryKeyField = primaryKeyField();

		var encounter = new IndexEncounterImpl(
			schema.getResources(),
			schema.isHighlightingInPostings()
		);
		encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
		encounter.updateValue(primaryKeyField.getName(), primaryKeyField.getDef());

		var term = primaryKeyField.getType().createPrimaryKeyTerm(encounter, primaryKey);

		/*
		 * The values of object fields carry the primary key of their document
		 * too, so the lookup has to say it wants the document of the block.
		 */
		var found = searcher.search(parentsOnly(new TermQuery(term)), 1);
		if(found.totalHits.value() == 0) {
			throw IndexExplainTargetNotFoundException.document(String.valueOf(primaryKey));
		}

		var document = found.scoreDocs[0].doc;
		if(hitsPath == null) {
			return document;
		}

		if(expands != null && !matches(searcher, expands, document)) {
			return document;
		}

		var value = MatchedChildren.child(
			searcher,
			nestedParents,
			hitsPath,
			document,
			valueIndex
		);

		if(value < 0) {
			throw IndexExplainTargetNotFoundException.value(
				String.valueOf(primaryKey),
				hitsPath,
				valueIndex
			);
		}

		return value;
	}

	/**
	 * Get whether one Lucene document matches a query, asked of the document
	 * rather than of the index: the query is run over the segment holding it
	 * and stopped as soon as it is reached or passed.
	 *
	 * @param searcher
	 * @param query
	 * @param docId
	 *   Lucene id of the document, over the searcher's reader
	 * @return
	 * @throws IOException
	 */
	private static boolean matches(
		IndexSearcher searcher,
		org.apache.lucene.search.Query query,
		int docId
	) throws IOException {
		var reader = searcher.getIndexReader();
		var context = reader.leaves().get(ReaderUtil.subIndex(docId, reader.leaves()));

		var weight = searcher.createWeight(
			searcher.rewrite(query),
			ScoreMode.COMPLETE_NO_SCORES,
			1f
		);

		var scorer = weight.scorer(context);
		if(scorer == null) {
			return false;
		}

		var wanted = docId - context.docBase;
		return scorer.iterator().advance(wanted) == wanted;
	}

	/**
	 * Ask Lucene for a page of results.
	 *
	 * @param searcher
	 * @param ranked
	 *   the query to run, with whatever ranks it already applied
	 * @param sort
	 *   the order to return results in, {@code null} for the best matches first
	 * @param wanted
	 *   how many results to rank, counted from the start rather than from the
	 *   page
	 * @param position
	 *   the hit to continue from, or {@code null} to start at the beginning
	 * @param backwards
	 *   if the results are the ones before the position rather than after it
	 * @param scores
	 *   if the score of each hit is worth computing
	 * @return
	 * @throws IOException
	 */
	private TopDocs topDocs(
		IndexSearcher searcher,
		org.apache.lucene.search.Query ranked,
		Sort sort,
		int wanted,
		SortKey position,
		boolean backwards,
		boolean scores
	) throws IOException {
		if(position == null) {
			return sort == null
				? searcher.search(ranked, wanted)
				: searcher.search(ranked, wanted, sort, scores);
		}

		var maxDoc = searcher.getIndexReader().maxDoc();
		if(sort == null && !backwards) {
			return searcher.searchAfter(
				SortKeys.toAfter(position, null, false, maxDoc),
				ranked,
				wanted
			);
		}

		return searcher.searchAfter(
			SortKeys.toAfter(position, sort, backwards, maxDoc),
			ranked,
			wanted,
			backwards ? SortKeys.reverse(sort) : sort,
			scores
		);
	}

	/**
	 * Work out what a search that found nothing can let go of to find
	 * something.
	 *
	 * Reached only from an empty page, which is what keeps relaxing from ever
	 * taking a result away: a search that found something never gets here. What
	 * it costs - a count per word of the text, and a pass per word let go of -
	 * is paid for by a search that was about to answer with nothing at all.
	 *
	 * @param searcher
	 * @param compiler
	 *   the compiler that compiled the search, still pointed at its locale
	 * @param request
	 * @return
	 *   what to search with instead and what was let go, or {@code null} when
	 *   there was nothing to give up or giving it up found nothing either
	 * @throws IOException
	 */
	/**
	 * Read the filters the text of a search holds, if it holds any.
	 *
	 * Runs on every search whose text a person typed, before it is compiled,
	 * and costs a walk over the words of the text against the units the
	 * schema declares and a lookup of each span of words in the dictionary of
	 * every field the settings read values of - nothing on an index that
	 * declares neither.
	 *
	 * @param request
	 * @param settings
	 *   the search settings, or {@code null} for the definition alone
	 * @param declared
	 *   the values the settings declare, compiled against this generation
	 * @param compiler
	 *   the compiler of the search, which resolves the fields read in the
	 *   locale of the search
	 * @param searcher
	 *   the searcher the values are looked up in
	 * @return
	 *   what to search with instead and what was read, or {@code null} when
	 *   there was nothing to read
	 * @throws IOException
	 *   if the values of a field cannot be read
	 */
	private Interpretation.Outcome interpret(
		SearchRequest request,
		SearchSettings.Snapshot settings,
		DeclaredValues declared,
		QueryCompiler compiler,
		IndexSearcher searcher
	) throws IOException {
		var dictionaries = compileValueDictionaries(settings);
		var values = dictionaries.isEmpty()
			? null
			: new ValueReader(
				dictionaries, declared, request.locale(), compiler, searcher.getIndexReader()
			);

		return Interpretation.read(schema, request.locale(), request.query(), values);
	}

	private Relaxation.Outcome relax(
		IndexSearcher searcher,
		QueryCompiler compiler,
		SearchRequest request
	) throws IOException {
		var relaxation = Relaxation.of(request.query());
		if(relaxation == null) {
			return null;
		}

		/*
		 * Assembled rather than compiled directly, so every question relaxing
		 * asks counts the unit the search answers with - value hits for a
		 * search whose hits are values. The heuristics compare the counts of
		 * words against each other, which holds for values the way it does for
		 * documents.
		 */
		return relaxation.run(
			clauses -> {
				var whole = clauses.newWithAll(request.filters());
				return anyMatch(searcher, assemble(compiler, request, whole).hits());
			},
			clauses -> searcher.count(assemble(compiler, request, clauses).hits())
		);
	}

	/**
	 * Ask whether a query matches anything, without working out how much.
	 *
	 * The search stops at the first document it finds and scores nothing,
	 * which is what separates this from counting - a query matching most of
	 * the index answers as quickly as one matching a single document.
	 *
	 * @param searcher
	 * @param query
	 * @return
	 * @throws IOException
	 */
	private static boolean anyMatch(
		IndexSearcher searcher,
		org.apache.lucene.search.Query query
	) throws IOException {
		return searcher.search(query, new CollectorManager<AnyMatch, Boolean>() {
			@Override
			public AnyMatch newCollector() {
				return new AnyMatch();
			}

			@Override
			public Boolean reduce(Collection<AnyMatch> collectors) {
				return collectors.stream().anyMatch(AnyMatch::found);
			}
		});
	}

	/**
	 * Remembers that a document was found and then refuses to look at any
	 * more, which is how {@link #anyMatch} stops at the first one.
	 */
	private static final class AnyMatch implements Collector {
		private boolean found;

		boolean found() {
			return found;
		}

		@Override
		public LeafCollector getLeafCollector(LeafReaderContext context) {
			if(found) {
				// An earlier segment answered, so the rest are not read at all
				throw new CollectionTerminatedException();
			}

			return new LeafCollector() {
				@Override
				public void setScorer(Scorable scorer) {
				}

				@Override
				public void collect(int doc) {
					found = true;
					throw new CollectionTerminatedException();
				}
			};
		}

		@Override
		public ScoreMode scoreMode() {
			return ScoreMode.COMPLETE_NO_SCORES;
		}
	}

	/**
	 * Refuse a field selection on values the index could never answer - the
	 * same rule whether the values come back beside each hit ({@code matched})
	 * or as the hits themselves ({@code hits}).
	 *
	 * Judged the way {@link DocumentReader} judges what {@code fields} asks
	 * back: refused rather than answered with the field left out of every
	 * value, which reads as values that never held it.
	 *
	 * @param path
	 *   name of the object field whose values are being reported
	 * @param fields
	 *   the fields of each value asked back, by their dotted paths
	 * @throws IndexSourceRequiredException
	 *   if only the copy of the document could answer a name and the index
	 *   keeps none - an object inside the value, or a field below a flattened
	 *   list there
	 * @throws IndexFieldUsageException
	 *   if a name could answer without the copy by being stored, and is not
	 * @throws IndexFieldNotFoundException
	 *   if a name is not a field inside the object
	 */
	private void valueFieldsReturnable(String path, SetIterable<String> fields) {
		for(var name : fields) {
			var nested = schema.getNestedField(name);
			if(nested.isEmpty() || !nested.get().path().equals(path)) {
				throw new IndexFieldNotFoundException(name);
			}

			if(!schema.isSourceStored()) {
				var field = nested.get().field();
				if(field.isObject()
					|| DocumentReader.underFlattenedList(schema, field, name)) {
					throw new IndexSourceRequiredException(name);
				}

				if(!field.isStored()) {
					throw new IndexFieldUsageException(name, "stored");
				}
			}
		}
	}

	/**
	 * The matched values of one asked-about object field, found for a whole
	 * page of results.
	 *
	 * @param found
	 *   the matches keyed by Lucene id, a document with none absent
	 * @param ranked
	 *   whether the clauses on the field rank its values, which is what orders
	 *   them by how well each matched rather than as the document gave them
	 * @param inside
	 *   the fields to keep of each value, by their name inside it, or
	 *   {@code null} to hand the values back whole
	 */
	private record MatchedPath(
		IntObjectMap<MatchedChildren.Matches> found,
		boolean ranked,
		SetIterable<String> inside
	) {
	}

	/**
	 * Shape which values matched for one hit, for every object field the
	 * search asked about.
	 *
	 * @param request
	 * @param matchedPaths
	 *   what {@link MatchedChildren} found for the page, per path
	 * @param doc
	 *   Lucene id of the hit
	 * @param source
	 *   the copy of the hit's document, or {@code null} when it has none
	 * @param reader
	 *   the reader of the page, which is what turns a value's own document
	 *   back into the value when there is no copy to read it from
	 * @param children
	 *   the documents of the hit's nested lists' values per path, or
	 *   {@code null} when none were read - without them and without a copy
	 *   the values are left out and only their number answers
	 * @return
	 */
	private ImmutableMap<String, SearchResult.Matched> matchedOf(
		SearchRequest request,
		MapIterable<String, MatchedPath> matchedPaths,
		int doc,
		Document source,
		DocumentReader reader,
		MapIterable<String, ListIterable<org.apache.lucene.document.Document>> children
	) {
		var result = Maps.mutable.<String, SearchResult.Matched>empty();

		request.matched().forEachKeyValue((path, options) -> {
			var forPath = matchedPaths.get(path);
			var matches = forPath.found().get(doc);
			if(matches == null) {
				matches = MatchedChildren.none();
			}

			var ordinals = matches.ordinals();
			if(forPath.ranked() && ordinals.length > 1) {
				ordinals = byScore(ordinals, matches.scores());
			}

			ImmutableList<Document> values = null;
			if(source != null) {
				var all = valuesAt(source, path);
				var picked = Lists.mutable.<Document>empty();
				var wanted = Math.min(options.limit(), ordinals.length);
				for(var i = 0; i < wanted; i++) {
					/*
					 * The block and the copy hold the values in the order the
					 * document gave them, so the position found among the
					 * children is the position in the copy. A value that is
					 * not there is one indexed before the copy was kept, and
					 * is left out the way a whole missing copy is.
					 */
					if(ordinals[i] < all.size()
						&& all.get(ordinals[i]) instanceof Document value) {
						picked.add(
							forPath.inside() == null
								? value
								: cut(value, forPath.inside())
						);
					}
				}

				values = picked.toImmutable();
			} else if(children != null && children.containsKey(path)) {
				/*
				 * Without a copy the values answer from their own documents,
				 * as far as their stored fields reach. The children come in
				 * block order, so the position found among them indexes
				 * straight into the list.
				 */
				var all = children.get(path);
				var picked = Lists.mutable.<Document>empty();
				var wanted = Math.min(options.limit(), ordinals.length);
				for(var i = 0; i < wanted; i++) {
					if(ordinals[i] < all.size()) {
						var value = reader.readNestedValue(path, all.get(ordinals[i]));
						picked.add(
							forPath.inside() == null
								? value
								: cut(value, forPath.inside())
						);
					}
				}

				values = picked.toImmutable();
			}

			result.put(path, new SearchResult.Matched(values, matches.count()));
		});

		return result.toImmutable();
	}

	/**
	 * Cut one matched value down to the fields that were asked for inside it.
	 * A field is kept by the name it has inside the value - a deeper one by
	 * the remaining path through the objects between - so every locale
	 * variant of a named field comes along, the same as when {@code fields}
	 * cuts an object.
	 */
	private static Document cut(Document value, SetIterable<String> names) {
		return DocumentReader.cutInner(value, names);
	}

	/**
	 * The values a document's copy holds at a concrete dotted path, in the
	 * order the document gave them. For a path below other objects that is
	 * the depth first order over the chain, which is the order the values'
	 * documents were written to the block in - so the position found among
	 * the children of a path is the position here.
	 *
	 * <p>Walked along the object chain the schema declares rather than by
	 * splitting the path, because a declared name may itself hold a dot and
	 * only the chain says where one object's name ends.
	 *
	 * @param source
	 *   the copy of the document
	 * @param path
	 *   concrete dotted path of an object field
	 * @return
	 *   the values, empty when the document holds none
	 */
	private List<Object> valuesAt(Document source, String path) {
		var chain = Lists.mutable.<String>empty();

		var name = path;
		var field = schema.getField(name).orElse(null);
		while(field != null) {
			var parent = schema.getEnclosingObjectOf(field, name).orElse(null);
			if(parent == null) {
				chain.add(0, name);
				break;
			}

			chain.add(0, name.substring(parent.length() + 1));
			name = parent;
			field = schema.getField(parent).orElse(null);
		}

		if(field == null) {
			return List.of();
		}

		var values = Lists.mutable.empty();
		collectAt(source, chain, 0, values);
		return values;
	}

	private static void collectAt(
		Document doc,
		ListIterable<String> chain,
		int level,
		MutableList<Object> values
	) {
		var name = chain.get(level);
		for(var value : doc.fields()) {
			if(!name.equals(value.name())) {
				continue;
			}

			if(level == chain.size() - 1) {
				values.add(value.value());
			} else if(value.value() instanceof Document inner) {
				collectAt(inner, chain, level + 1, values);
			}
		}
	}

	/**
	 * Order the matched values best first, keeping the order the document gave
	 * them between values that scored the same.
	 */
	private static int[] byScore(int[] ordinals, float[] scores) {
		var order = new Integer[ordinals.length];
		for(var i = 0; i < order.length; i++) {
			order[i] = i;
		}

		Arrays.sort(order, (a, b) -> Float.compare(scores[b], scores[a]));

		var sorted = new int[ordinals.length];
		for(var i = 0; i < sorted.length; i++) {
			sorted[i] = ordinals[order[i]];
		}

		return sorted;
	}

	/**
	 * What counting the facets of a search found.
	 *
	 * @param counts
	 *   the counts per value, keyed by the name of each facet
	 * @param total
	 *   how many documents the whole search matches. Counting collects every
	 *   match of the query and filters, so the number is exact and the search
	 *   does not have to count again
	 */
	private record Faceted(
		ImmutableMap<String, SearchResult.Facet> counts,
		long total
	) {
	}

	/**
	 * Count the matches per value for every facet of the search.
	 *
	 * A facet is counted sideways of the filter entries it
	 * {@link Facet#excludes(String) excludes} - by default the ones on its own
	 * field: those are left out of its scope, so ticking a value keeps the
	 * other values of that field visible and countable, while the query and
	 * every other filter narrow the counts the way they narrow the hits.
	 * Facets that exclude no filter of the search all share the scope of the
	 * search itself, so the matches are collected once per distinct scope
	 * rather than once per facet. The facets of one scope are also counted in
	 * one walk of those matches - see {@link FacetWalk} - so another facet
	 * adds the doc values it reads, not another iteration.
	 *
	 * A facet over a field inside an object counts the values of that object
	 * instead - the ones the search matched, which is what its {@code nested}
	 * clauses say - and rolls them up, so it answers how many documents hold
	 * each value the way every other facet does. Its scope is worked out the
	 * same way, a {@code nested} filter being excludable by its field path
	 * like any other entry. A scope with no {@code nested} clause left on the
	 * path matches every value of each document it matches, so the documents
	 * alone say which values matched: such a facet shares the document
	 * collection of the facets over fields of the index, and counts every
	 * value below each matched document - see {@link FacetMatches}. Only a
	 * scope that still narrows the values collects them, one collection per
	 * object field and set of kept filters.
	 *
	 * A facet naming the values it counts with {@code when} and
	 * {@code fallback} reads them off each document, so it is counted over the
	 * documents the way a facet over a field of the index is, whatever the
	 * search asked of the values - see {@link ChainRangeFacetCount}.
	 *
	 * A facet over a field whose values are paths counts a level of the tree at
	 * a time and answers the counts nested. The scope is worked out the same
	 * way, which is what keeps the sideways rule true down a tree: the filter
	 * that drilled into a level is a filter on the facet's own field, so it is
	 * left out and the levels beside the chosen one stay countable.
	 *
	 * What a facet answered over a scope is kept per reader and answered
	 * again to the next search asking for the same facet over the same scope
	 * - see {@link FacetStates.Scope} for what makes two scopes the same -
	 * and the matches of the search are only collected when something still
	 * needs them. A search every facet of which is answered that way pays a
	 * count for its total, or nothing where that was kept too.
	 *
	 * A scope with no clauses left in it is everything the index holds - a
	 * search with facets but nothing narrowing it, and the facet counting
	 * sideways of the only filter of the search, both ask for it. Its matches
	 * are built from what the segments already know rather than searched
	 * for, see {@link #everythingHeld}, and what each segment counts for it
	 * is kept across reopens, so a search after a refresh counts the new
	 * segments alone.
	 *
	 * A search whose hits are the values of an object field, whatever the
	 * document, counts differently enough - the counts are of values - that
	 * it is counted apart, in {@link #countValueFacets}. A search that
	 * expands only some of its documents is counted here: its page holds hits
	 * of both kinds, and the only count that describes all of them is of the
	 * documents they came from. A colour holding twelve products holds twelve
	 * however many of them chose to answer as their variants.
	 *
	 * @param settingsVersion
	 *   the version of the search settings the search ran under, or
	 *   {@code null} where it ran under none - part of what a kept answer is
	 *   keyed by
	 * @param clauses
	 *   the clauses the search ran with, query and filters together
	 * @param assembled
	 *   those clauses assembled, for the documents of the search and the query
	 *   its hits come from
	 * @param collected
	 *   the matches of the search where the caller already collected them, or
	 *   {@code null} to collect them here if a facet or the total needs them -
	 *   either way the scope of every facet no filter names
	 */
	private Faceted countFacets(
		IndexSearcher searcher,
		QueryCompiler compiler,
		SearchRequest request,
		String settingsVersion,
		DeclaredValues declared,
		ListIterable<Query> clauses,
		Assembled assembled,
		List<FacetsCollector.MatchingDocs> collected
	) throws IOException {
		if(request.hits() != null && request.hits().isEveryDocument()) {
			return countValueFacets(
				searcher, compiler, request, settingsVersion, declared, clauses, assembled, collected
			);
		}

		var documents = assembled.documents();
		var reader = searcher.getIndexReader();
		var filterPaths = request.filters().collect(Index::filterPathOf);

		var whole = collected;

		/*
		 * The matches of everything the index holds, built the first time a
		 * facet's scope is nothing narrower and not already answered. The
		 * whole search is that scope when nothing narrows it.
		 */
		var everything = clauses.isEmpty() ? whole : null;

		var collectors = Maps.mutable.<ImmutableList<Query>, List<FacetsCollector.MatchingDocs>>empty();
		var values = Maps.mutable.<Pair<String, ImmutableList<Query>>, FacetMatches>empty();
		var counts = Maps.mutable.<String, SearchResult.Facet>empty();
		var walks = Maps.mutable.<FacetMatches, MutableList<PendingFacet>>empty();

		for(var facet : request.facets()) {
			var filters = keptFilters(request.filters(), filterPaths, facet);
			var sideways = filters.size() != request.filters().size();

			var nested = schema.getNestedField(facet.field());
			var scoped = sideways
				? request.query().newWithAll(filters)
				: clauses;

			var scope = scopeOf(request, settingsVersion, null, scoped);
			var kept = caches.facetScopes().countsOf(reader, scope, facet);
			if(kept != null) {
				counts.put(facet.name(), kept);
				continue;
			}

			/*
			 * A facet naming its values with `when` and `fallback` reads them
			 * off each document itself, so it counts documents whatever the
			 * search asked of the values.
			 */
			var countsValues = nested.isPresent() && !facet.selects();

			FacetMatches matches;
			if(countsValues && compiler.narrowsValues(nested.get().path(), scoped)) {
				/*
				 * Something asked of the values, so only a walk of them tells
				 * which of a document's values matched: the scope is the
				 * values, one collection per object field and set of kept
				 * filters.
				 */
				var path = nested.get().path();
				var key = Tuples.pair(path, filters);
				matches = values.get(key);
				if(matches == null) {
					var scopedDocuments = sideways
						? assemble(compiler, request, scoped).documents()
						: documents;

					matches = FacetMatches.rolledUp(
						collect(searcher, compiler.compileNestedValues(path, scopedDocuments, scoped)),
						nestedParents
					);
					values.put(key, matches);
				}
			} else {
				/*
				 * The documents alone say what matched - for a facet inside
				 * an object, every value of each of them - and the scope is
				 * the documents, shared by every facet over the same clauses.
				 */
				List<FacetsCollector.MatchingDocs> hits;
				if(scoped.isEmpty()) {
					if(everything == null) {
						everything = everythingHeld(reader);
					}

					hits = everything;
				} else if(sideways) {
					hits = collectors.get(filters);
					if(hits == null) {
						hits = collect(searcher, assemble(compiler, request, scoped).documents());
						collectors.put(filters, hits);
					}
				} else {
					if(whole == null) {
						whole = collect(searcher, documents);
					}

					hits = whole;
				}

				matches = countsValues
					? FacetMatches.everyValue(hits, nestedParents)
					: FacetMatches.of(hits);

				if(scoped.isEmpty()) {
					matches = matches.wholeDocuments();
				}
			}

			walks.getIfAbsentPut(matches, Lists.mutable::empty).add(
				new PendingFacet(
					facet,
					scope,
					prepareFacet(
						compiler, facet, matches, declared.localized(facet.field(), request.locale())
					)
				)
			);
		}

		countWalks(reader, walks, counts);

		return new Faceted(
			counts.toImmutable(),
			totalOf(
				searcher,
				scopeOf(request, settingsVersion, null, clauses),
				documents,
				whole,
				everything
			)
		);
	}

	/**
	 * Count the facets of a search whose hits are the matched values of one
	 * object field, where the counts are of those hits rather than of
	 * documents.
	 *
	 * A facet over a field inside the path counts the value hits per value
	 * directly - each hit holds its own values, and no rolling up is wanted
	 * because a hit is the unit being counted. A facet over a field of the
	 * index counts each value hit into what the document holding it says
	 * there, so a brand facet answers how many matching variants each brand
	 * has. A facet over a field inside another object is refused: its values
	 * are not the hits and not on the documents either, so no count of it
	 * describes this result set. A facet naming its values with {@code when}
	 * and {@code fallback} reads one set of them per document, wherever its
	 * fields sit, and counts each value hit into what the document holding it
	 * reads - the same as a field of the index.
	 *
	 * The sideways rule holds unchanged - a facet leaves the filter entries it
	 * {@link Facet#excludes(String) excludes} out of its scope - and a scope
	 * is the value hits of that narrowed search, assembled the same way the
	 * search itself is.
	 *
	 * What a facet answered over a scope is kept per reader the way
	 * {@link #countFacets} keeps it, under the path as well as the scope,
	 * because the same facet counts other values over another path. A scope
	 * with no clauses left in it is every value of the path the reader holds,
	 * and what each segment counts for it is kept across reopens. A path
	 * holds several times the documents, so a walk skipped here is worth more
	 * than one skipped over documents.
	 *
	 * @param settingsVersion
	 *   the version of the search settings the search ran under, or
	 *   {@code null} where it ran under none
	 * @param clauses
	 *   the clauses the search ran with, query and filters together
	 * @param assembled
	 *   those clauses assembled
	 * @param collected
	 *   the matches of the search - its value hits - where the caller already
	 *   collected them, or {@code null} to collect them here when a facet or
	 *   the total needs them
	 */
	private Faceted countValueFacets(
		IndexSearcher searcher,
		QueryCompiler compiler,
		SearchRequest request,
		String settingsVersion,
		DeclaredValues declared,
		ListIterable<Query> clauses,
		Assembled assembled,
		List<FacetsCollector.MatchingDocs> collected
	) throws IOException {
		var reader = searcher.getIndexReader();
		var filterPaths = request.filters().collect(Index::filterPathOf);
		var path = request.hits().path();

		var whole = collected;

		/*
		 * The value hits of everything the index holds, collected the first
		 * time a facet's scope is nothing narrower and not already answered.
		 * The whole search is that collection when nothing narrows it.
		 */
		var everything = clauses.isEmpty() ? whole : null;

		var collectors = Maps.mutable.<ImmutableList<Query>, List<FacetsCollector.MatchingDocs>>empty();
		var counts = Maps.mutable.<String, SearchResult.Facet>empty();
		var walks = Maps.mutable.<FacetMatches, MutableList<PendingFacet>>empty();

		for(var facet : request.facets()) {
			/*
			 * A facet naming its values with `when` and `fallback` reads them
			 * off the document of each hit, the way a field of the index is
			 * read, wherever its fields sit.
			 */
			var nested = facet.selects()
				? Optional.<IndexSchema.NestedField>empty()
				: schema.getNestedField(facet.field());
			if(nested.isPresent() && !nested.get().path().equals(path)) {
				throw new IndexQueryException(
					ERROR_HITS_FACET_UNSUPPORTED,
					"field", facet.field(),
					"path", path
				);
			}

			var filters = keptFilters(request.filters(), filterPaths, facet);
			var sideways = filters.size() != request.filters().size();
			var scoped = sideways
				? request.query().newWithAll(filters)
				: clauses;

			var scope = scopeOf(request, settingsVersion, path, scoped);
			var kept = caches.facetScopes().countsOf(reader, scope, facet);
			if(kept != null) {
				counts.put(facet.name(), kept);
				continue;
			}

			List<FacetsCollector.MatchingDocs> hits;
			if(scoped.isEmpty()) {
				if(everything == null) {
					everything = collect(
						searcher,
						assemble(compiler, request, Lists.immutable.<Query>empty()).hits()
					);
				}

				hits = everything;
			} else if(sideways) {
				hits = collectors.get(filters);
				if(hits == null) {
					hits = collect(searcher, assemble(compiler, request, scoped).hits());
					collectors.put(filters, hits);
				}
			} else {
				if(whole == null) {
					whole = collect(searcher, assembled.hits());
				}

				hits = whole;
			}

			var matches = nested.isPresent()
				? FacetMatches.values(hits)
				: FacetMatches.parentsByValue(hits, nestedParents);

			if(scoped.isEmpty()) {
				matches = matches.wholeValues(path);
			}

			walks.getIfAbsentPut(matches, Lists.mutable::empty).add(
				new PendingFacet(
					facet,
					scope,
					prepareFacet(
						compiler, facet, matches, declared.localized(facet.field(), request.locale())
					)
				)
			);
		}

		countWalks(reader, walks, counts);

		return new Faceted(
			counts.toImmutable(),
			totalOf(
				searcher,
				scopeOf(request, settingsVersion, path, clauses),
				assembled.hits(),
				whole,
				everything
			)
		);
	}

	/**
	 * What a facet of the search is counted over, as far as the reader is
	 * concerned - see {@link FacetStates.Scope}.
	 *
	 * @param path
	 *   the object field whose values the matches are, or {@code null} where
	 *   they are documents
	 * @param clauses
	 *   the clauses narrowing the scope
	 */
	private FacetStates.Scope scopeOf(
		SearchRequest request,
		String settingsVersion,
		String path,
		ListIterable<Query> clauses
	) {
		return new FacetStates.Scope(
			path,
			request.locale(),
			settingsVersion,
			definitionVersion,
			clauses.toImmutable()
		);
	}

	/**
	 * The exact total of a search, which is what the caller is promised: read
	 * off its matches where they were collected, kept per scope so that a
	 * search every facet of which was answered from what was kept collects
	 * nothing, and counted on its own otherwise - a count skips the
	 * collection a facet would have needed.
	 *
	 * @param scope
	 *   the scope of the search itself
	 * @param query
	 *   what the search matches, for counting
	 * @param whole
	 *   the matches of the search, where they were collected
	 * @param everything
	 *   the matches of everything the index holds, where they were built -
	 *   the matches of the search when nothing narrows it
	 */
	private long totalOf(
		IndexSearcher searcher,
		FacetStates.Scope scope,
		org.apache.lucene.search.Query query,
		List<FacetsCollector.MatchingDocs> whole,
		List<FacetsCollector.MatchingDocs> everything
	) throws IOException {
		var reader = searcher.getIndexReader();

		long total;
		if(whole != null) {
			total = matchCount(whole);
		} else if(everything != null && scope.clauses().isEmpty()) {
			total = matchCount(everything);
		} else {
			var kept = caches.facetScopes().totalOf(reader, scope);
			if(kept != null) {
				return kept;
			}

			total = searcher.count(query);
		}

		caches.facetScopes().keepTotal(reader, scope, total);
		return total;
	}

	/**
	 * The filter entries a facet's counts are narrowed by - every entry of the
	 * search except the ones the facet excludes.
	 *
	 * @param filterPaths
	 *   the field path of each entry, aligned with {@code filters} - worked
	 *   out once per search rather than once per facet
	 */
	private static ImmutableList<Query> keptFilters(
		ImmutableList<Query> filters,
		ListIterable<String> filterPaths,
		Facet facet
	) {
		var kept = Lists.mutable.<Query>empty();
		for(var i = 0; i < filters.size(); i++) {
			if(!facet.excludes(filterPaths.get(i))) {
				kept.add(filters.get(i));
			}
		}

		return kept.toImmutable();
	}

	/**
	 * The field path a filter entry is excluded by, see
	 * {@link Facet#excludes(String)}.
	 *
	 * A {@code field} entry is the field it names. A {@code nested} entry is
	 * the one field path its clauses read, or - when they read several - the
	 * most specific path covering all of them, down to the object field
	 * itself. The entry is one condition however many fields it touches, so
	 * its path is only as specific as the whole of it.
	 */
	private static String filterPathOf(Query filter) {
		if(filter instanceof FieldQuery field) {
			return field.field();
		}

		var nested = (NestedQuery) filter;
		var named = Lists.mutable.<String>empty();
		collectFieldPaths(nested.clauses(), nested.path(), named);

		String path = null;
		for(var name : named) {
			path = path == null ? name : commonPath(path, name);
		}

		return path == null ? nested.path() : path;
	}

	/**
	 * Collect the dotted paths of every field the clauses read, the object
	 * field itself standing in for a clause that covers all of its fields.
	 */
	private static void collectFieldPaths(
		ListIterable<Query> clauses,
		String path,
		MutableList<String> collected
	) {
		for(var clause : clauses) {
			switch(clause) {
				case FieldQuery q -> collected.add(q.field());
				case TextQuery q -> {
					if(q.fields().isEmpty()) {
						collected.add(path);
					} else {
						collected.addAllIterable(q.fields().keysView());
					}
				}
				case AndQuery q -> collectFieldPaths(q.clauses(), path, collected);
				case OrQuery q -> collectFieldPaths(q.clauses(), path, collected);
				case NotQuery q -> collectFieldPaths(q.clauses(), path, collected);
				case BoostQuery q -> collectFieldPaths(q.clauses(), path, collected);
				case NestedQuery q -> collected.add(q.path());
				case KnnQuery q -> collected.add(q.field());
				case FuseQuery q -> {
					for(var ranking : q.rankings()) {
						collectFieldPaths(ranking.clauses(), path, collected);
					}

					collectFieldPaths(q.filter(), path, collected);
				}
			}
		}
	}

	/**
	 * The longest path two dotted paths share whole segments of, empty when
	 * they share none.
	 */
	private static String commonPath(String a, String b) {
		var left = a.split("\\.");
		var right = b.split("\\.");

		var shared = 0;
		while(shared < left.length && shared < right.length
			&& left[shared].equals(right[shared])) {
			shared++;
		}

		return String.join(".", Arrays.copyOf(left, shared));
	}

	/**
	 * Prepare one facet of a search for the walk of its scope.
	 *
	 * @throws IndexFieldUsageException
	 *   if the facet asks for a level of a tree from a field whose values are
	 *   not paths
	 * @param declared
	 *   the order and labels the search settings declare for the values of
	 *   the field, in the locale of the search, or {@code null} where they
	 *   declare none
	 * @throws IndexQueryException
	 *   if the facet asks for the values starting with a prefix from a field
	 *   whose values are paths through a tree, or names its values with
	 *   {@code when} or {@code fallback} without counting into ranges
	 */
	private FacetCount prepareFacet(
		QueryCompiler compiler,
		Facet facet,
		FacetMatches scope,
		DeclaredValues.Localized declared
	) {
		if(facet.ranges().isEmpty() && facet.selects()) {
			throw new IndexQueryException(
				QueryCompiler.FACET_CHAIN_UNSUPPORTED,
				"field", facet.field()
			);
		}

		if(facet.ranges().isEmpty() && compiler.isHierarchical(facet.field())) {
			if(facet.prefix() != null) {
				throw new IndexQueryException(ERROR_FACET_PREFIX_ON_A_TREE, "field", facet.field());
			}

			return compiler.hierarchyFacetCounter(facet.field())
				.prepare(scope, facet.path(), facet.depth(), facet.limit(), facet.order());
		}

		if(facet.ranges().isEmpty()) {
			/*
			 * Counting a level of a tree is what a field holding paths answers
			 * and no other field can, so asking any other for it is refused
			 * rather than answered with the whole values.
			 */
			if(facet.asksForATree()) {
				throw new IndexFieldUsageException(facet.field(), "hierarchy");
			}

			return compiler.facetCounter(facet.field())
				.prepare(
					scope,
					facet.limit(),
					facet.order(),
					facet.prefix(),
					facet.prefixEdits(),
					declared
				);
		}

		var counter = compiler.rangeFacetCounter(facet.field(), facet.ranges());
		return facet.selects()
			? counter.prepare(scope, compiler.facetChain(facet))
			: counter.prepare(scope);
	}

	/**
	 * Walk every gathered scope, read the facets counted over it and keep
	 * what each answered for the next search asking for it - see
	 * {@link FacetStates}.
	 *
	 * <p>The walks run on the search threads of the node beside the thread of
	 * the request. A walk with several facets is split between threads by its
	 * facets: each part walks the same matches and feeds its own facets, and a
	 * facet is fed by one thread from start to end, so no count is shared
	 * between threads. The matches are read once per part rather than once
	 * per walk, which is cheap next to the counting - see {@link FacetWalk}.
	 * A node with no search threads walks each scope once, as one part.
	 *
	 * <p>The work of a walk is its matches times its facets, which is what
	 * says how many parts it is worth - see {@link SearchThreads#pieceWork()}
	 * - and whether the walks are worth handing over at all. A walk over
	 * everything the reader holds counts as no work: what each segment
	 * counted for it is kept across searches, so the walk reads counts rather
	 * than making them, and splitting it wakes threads for nothing.
	 *
	 * @param walks
	 *   the facets waiting per scope
	 * @param counts
	 *   where each facet's result goes, by facet name
	 */
	private void countWalks(
		IndexReader reader,
		MutableMap<FacetMatches, MutableList<PendingFacet>> walks,
		MutableMap<String, SearchResult.Facet> counts
	) throws IOException {
		var facets = 0;
		for(var pending : walks.valuesView()) {
			facets += pending.size();
		}

		/*
		 * Every thread gets a part of the counting to do, shared out across
		 * the walks by how many facets each holds - and no finer than the
		 * work justifies, since a part with nobody to run it or with too
		 * little in it only pays for being handed over.
		 */
		var threads = searchThreads.pieces();
		var pieceWork = searchThreads.pieceWork();
		var parts = new ArrayList<Callable<Void>>();
		var work = 0L;
		for(var walk : walks.keyValuesView()) {
			var matches = walk.getOne();
			var counting = walk.getTwo().collect(PendingFacet::count);

			var walkWork = matches.whole() != null
				? 0L
				: matchCount(matches.hits()) * counting.size();
			work += walkWork;

			var share = 1;
			if(threads > 1 && walkWork > 0) {
				share = (int) Math.ceil(counting.size() * (double) threads / facets);
				share = Math.min(share, counting.size());
				share = (int) Math.min(share, Math.max(1, walkWork / Math.max(1, pieceWork)));
				share = Math.max(1, share);
			}

			for(var i = 0; i < share; i++) {
				var part = counting.subList(
					i * counting.size() / share,
					(i + 1) * counting.size() / share
				);

				parts.add(() -> {
					FacetWalk.walk(matches, part);
					return null;
				});
			}
		}

		searchThreads.invokeAll(parts, work);

		for(var walk : walks.keyValuesView()) {
			for(var pending : walk.getTwo()) {
				var counted = pending.count().result();
				counts.put(pending.facet().name(), counted);
				caches.facetScopes().keepCounts(reader, pending.scope(), pending.facet(), counted);
			}
		}
	}

	/**
	 * One facet waiting for the walk of its scope.
	 *
	 * @param scope
	 *   what the facet is counted over, which is what its result is kept
	 *   under
	 * @param count
	 *   the counting, ready to be fed by the walk
	 */
	private record PendingFacet(Facet facet, FacetStates.Scope scope, FacetCount count) {
	}

	/**
	 * How many documents of a segment one call into
	 * {@link DocIdSetIterator#intoBitSet(int, FixedBitSet, int)} covers.
	 *
	 * <p>Large enough that asking the {@link SearchDeadline} between windows
	 * costs nothing next to filling them, and small enough that a search over
	 * a spent budget stops within a fraction of a millisecond.
	 */
	private static final int COLLECT_WINDOW = 8192;

	/**
	 * Collect the matches of a query, one entry per segment holding any.
	 *
	 * <p>The matches of a segment are poured from the query's iterator into a
	 * {@link FixedBitSet} through
	 * {@link DocIdSetIterator#intoBitSet(int, FixedBitSet, int)}. The
	 * iterators of conjunctions, bitsets and point ranges fill a bitset a
	 * machine word at a time, while a {@link Collector} is handed one document
	 * at a time and pays a call per match. The walk of the scope reads the
	 * words too, and a facet over a wide scope counts a value at a time
	 * against them - see {@link FacetWalk}.
	 *
	 * <p>The weight is created through the searcher, so the query cache still
	 * holds the filters a search repeats. A query does not exclude deleted
	 * documents, so the live documents of the segment are applied to the
	 * bitset once it is filled.
	 *
	 * <p>Iterating a scorer runs the two-phase check of the queries that have
	 * one, so the bitset holds what matched and never an approximation.
	 *
	 * <p>The segments are poured on the search threads of the node beside the
	 * thread of the request, each into a bitset of its own, and the matches
	 * are answered in the order of the segments however the pouring was
	 * shared out. What the query expects to match in a segment, as its scorer
	 * estimates it, is the work of pouring it: segments in a row are handed
	 * over together until they hold a piece of work between them, so a small
	 * segment does not cost a handover of its own, and a query expecting too
	 * little in all to be worth handing over is poured on the request thread
	 * - see {@link SearchThreads#pieceWork()}. A segment is poured in windows, and the
	 * {@link SearchDeadline} of the search is asked between them instead of
	 * per document. Collection over a spent budget stops where it is and
	 * leaves the segments not yet started untouched, so counts made from it
	 * describe part of the index and are not kept - see {@link FacetStates}.
	 */
	private List<FacetsCollector.MatchingDocs> collect(
		IndexSearcher searcher,
		org.apache.lucene.search.Query query
	) throws IOException {
		var weight = searcher.createWeight(
			searcher.rewrite(query),
			ScoreMode.COMPLETE_NO_SCORES,
			1f
		);

		var pieceWork = searchThreads.pieceWork();
		var pieces = new ArrayList<Callable<List<FacetsCollector.MatchingDocs>>>();
		var work = 0L;

		var group = new ArrayList<Segment>();
		var groupWork = 0L;
		for(var context : searcher.getIndexReader().leaves()) {
			var supplier = weight.scorerSupplier(context);
			if(supplier == null) {
				continue;
			}

			// An estimate, and one a scorer may answer with the whole range of a long
			var cost = supplier.cost();
			work = Math.min(Long.MAX_VALUE - work, cost) + work;
			groupWork = Math.min(Long.MAX_VALUE - groupWork, cost) + groupWork;

			group.add(new Segment(supplier, context));
			if(groupWork >= pieceWork) {
				pieces.add(collecting(group));
				group = new ArrayList<>();
				groupWork = 0;
			}
		}

		if(!group.isEmpty()) {
			pieces.add(collecting(group));
		}

		var matches = new ArrayList<FacetsCollector.MatchingDocs>();
		for(var collected : searchThreads.invokeAll(pieces, work)) {
			matches.addAll(collected);
		}

		return matches;
	}

	/**
	 * A segment waiting to be poured, with the scorer of the query over it.
	 */
	private record Segment(ScorerSupplier supplier, LeafReaderContext context) {
	}

	/**
	 * One piece of collecting: the segments of the group poured in order,
	 * answering the matches of the ones holding any.
	 */
	private static Callable<List<FacetsCollector.MatchingDocs>> collecting(List<Segment> group) {
		return () -> {
			var matches = new ArrayList<FacetsCollector.MatchingDocs>(group.size());
			for(var segment : group) {
				var collected = collect(segment.supplier(), segment.context());
				if(collected != null) {
					matches.add(collected);
				}
			}

			return matches;
		};
	}

	/**
	 * Collect the matches of one segment, see {@link #collect(IndexSearcher,
	 * org.apache.lucene.search.Query)}.
	 *
	 * @param supplier
	 *   the scorer of the query over the segment, made on the thread of the
	 *   request so that the query cache sees every segment from one place
	 * @return
	 *   the matches, or {@code null} where the segment holds none or the
	 *   budget had already run out when its turn came
	 */
	private static FacetsCollector.MatchingDocs collect(
		ScorerSupplier supplier,
		LeafReaderContext context
	) throws IOException {
		if(SearchDeadline.INSTANCE.shouldExit()) {
			return null;
		}

		var leaf = context.reader();
		var maxDoc = leaf.maxDoc();
		var documents = new FixedBitSet(maxDoc);

		var iterator = supplier.get(Long.MAX_VALUE).iterator();
		for(var doc = iterator.nextDoc(); doc < maxDoc; doc = iterator.docID()) {
			if(SearchDeadline.INSTANCE.shouldExit()) {
				break;
			}

			iterator.intoBitSet(
				(int) Math.min((long) doc + COLLECT_WINDOW, maxDoc),
				documents,
				0
			);
		}

		var liveDocs = leaf.getLiveDocs();
		if(liveDocs instanceof FixedBitSet live) {
			documents.and(live);
		} else if(liveDocs != null) {
			var doc = documents.nextSetBit(0);
			while(doc != DocIdSetIterator.NO_MORE_DOCS) {
				if(!liveDocs.get(doc)) {
					documents.clear(doc);
				}

				doc = doc + 1 < maxDoc
					? documents.nextSetBit(doc + 1)
					: DocIdSetIterator.NO_MORE_DOCS;
			}
		}

		var count = documents.cardinality();
		if(count == 0) {
			return null;
		}

		return new FacetsCollector.MatchingDocs(
			context,
			new BitDocIdSet(documents, count),
			count,
			null
		);
	}

	/**
	 * The matches of everything the index holds - every live document of the
	 * index in every segment - which is the scope of a facet the clauses of
	 * the search leave alone.
	 *
	 * Built from what is already known rather than searched for: which Lucene
	 * documents of a segment are documents of the index is the parents bitset
	 * kept per segment core, and which of them are live is the segment's own
	 * to say. Nothing here runs against the {@link SearchDeadline}, so the
	 * scope is always whole and what a segment counts for it can be kept, and
	 * a segment without deletions hands over the bitset it already holds
	 * rather than a copy.
	 */
	private List<FacetsCollector.MatchingDocs> everythingHeld(IndexReader reader)
		throws IOException
	{
		var matches = new ArrayList<FacetsCollector.MatchingDocs>();
		for(var context : reader.leaves()) {
			var leaf = context.reader();
			var maxDoc = leaf.maxDoc();
			var liveDocs = leaf.getLiveDocs();

			FixedBitSet documents;
			if(schema.hasNestedFields()) {
				var parents = nestedParents.getBitSet(context);
				if(parents == null) {
					continue;
				}

				if(liveDocs == null && parents instanceof FixedBitSet fixed) {
					documents = fixed;
				} else {
					documents = new FixedBitSet(maxDoc);
					var iterator = new BitSetIterator(parents, maxDoc);
					for(
						var doc = iterator.nextDoc();
						doc != DocIdSetIterator.NO_MORE_DOCS;
						doc = iterator.nextDoc()
					) {
						if(liveDocs == null || liveDocs.get(doc)) {
							documents.set(doc);
						}
					}
				}
			} else {
				documents = new FixedBitSet(maxDoc);
				if(liveDocs == null) {
					documents.set(0, maxDoc);
				} else {
					for(var doc = 0; doc < maxDoc; doc++) {
						if(liveDocs.get(doc)) {
							documents.set(doc);
						}
					}
				}
			}

			var count = documents.cardinality();
			if(count > 0) {
				matches.add(new FacetsCollector.MatchingDocs(
					context,
					new BitDocIdSet(documents, count),
					count,
					null
				));
			}
		}

		return matches;
	}

	/**
	 * Get how many documents a collection of matches holds, which for matches
	 * collected over a whole search is its exact total.
	 */
	private static long matchCount(List<FacetsCollector.MatchingDocs> matches) {
		var total = 0L;
		for(var docs : matches) {
			total += docs.totalHits();
		}

		return total;
	}

	/**
	 * Prepare the latest reader of this index for counting facets, ahead of
	 * the first search that asks - what a {@link FacetWarmer} runs after the
	 * reader is replaced.
	 *
	 * <p>Every faceted field the reader holds values for is counted over the
	 * scope nothing narrows - everything the index holds, as documents - the
	 * way a search with facets and no clauses counts it, one field at a time.
	 * That walk fills {@link FacetStates} for the reader: the ordinal
	 * map of the field, the columns and postings of every segment, and what
	 * each segment counts for the scope. A field a search can facet on is
	 * found the way the search finds it, by name through the schema, so a
	 * field the schema names by a pattern is prepared under every name the
	 * documents gave it. A localized field is prepared in every locale it
	 * holds values in. The scope a search over the values of an object field
	 * counts is not prepared: it is asked for far less often, and its matches
	 * are collected rather than known.
	 *
	 * <p>The reader is held open through a handle for as long as the warm
	 * runs, as any search holds it. Between fields the warm asks whether the
	 * reader is still the latest, and gives up when it is not: that reader is
	 * no longer handed out, and the index has queued itself for the newer
	 * one. A warm runs under no {@link SearchDeadline}, so everything it
	 * counts is kept.
	 *
	 * <p>The fields whose values the search settings suggest or read out of
	 * a search box, see {@link SuggestFields} and {@link ValueDictionaries},
	 * also have their folded dictionaries built for every new segment, so the
	 * first keystroke after a reopen does not fold them.
	 *
	 * @param settings
	 *   the search settings of the index, or {@code null} to prepare the
	 *   facets alone
	 * @return
	 *   how the warm ended; {@link FacetWarmer.Outcome#SUPERSEDED} where
	 *   the index holds no searcher yet, is closed, or replaced its reader
	 *   before every field was prepared
	 * @throws IOException
	 *   if preparing a field failed
	 */
	FacetWarmer.Outcome warmFacets(SearchSettings.Snapshot settings) throws IOException {
		IndexSearcherManager.Handle handle;

		syncLock.readLock().lock();
		try {
			if(state == IndexState.CLOSED) {
				return FacetWarmer.Outcome.SUPERSEDED;
			}

			try {
				handle = searcherManager.acquire();
			} catch(IllegalStateException e) {
				// Nothing opened yet, or closed underneath - the next reopen queues again
				return FacetWarmer.Outcome.SUPERSEDED;
			}
		} finally {
			syncLock.readLock().unlock();
		}

		try(handle) {
			var searcher = handle.getSearcher();
			var reader = searcher.getIndexReader();

			var targets = facetedFieldsOf(reader);
			if(targets.isEmpty()) {
				return FacetWarmer.Outcome.COMPLETED;
			}

			var everything = everythingHeld(reader);
			for(var target : targets) {
				if(!searcherManager.isLatest(searcher)) {
					return FacetWarmer.Outcome.SUPERSEDED;
				}

				var compiler = new QueryCompiler(schema, target.locale(), nestedParents, caches.automata());
				var nested = schema.getNestedField(target.field());
				var matches = (nested.isPresent()
					? FacetMatches.everyValue(everything, nestedParents)
					: FacetMatches.of(everything)
				).wholeDocuments();

				var count = prepareFacet(compiler, Facet.of(target.field()), matches, null);
				FacetWalk.walk(matches, Lists.immutable.of(count));
			}

			var folded = foldedFieldsOf(settings);
			for(var target : targets) {
				if(!folded.contains(target.field())) {
					continue;
				}

				if(!searcherManager.isLatest(searcher)) {
					return FacetWarmer.Outcome.SUPERSEDED;
				}

				var compiler = new QueryCompiler(schema, target.locale(), nestedParents, caches.automata());
				if(!(compiler.facetCounter(target.field()) instanceof FacetCounter.Strings strings)) {
					continue;
				}

				for(var leaf : reader.leaves()) {
					var values = leaf.reader().getSortedSetDocValues(strings.field());
					if(values != null) {
						FacetStates.foldedTermsOf(leaf, strings.field(), strings.normalizer(), values);
					}
				}
			}

			return FacetWarmer.Outcome.COMPLETED;
		} catch(AlreadyClosedException e) {
			// The index closed while the warm was reading it
			return FacetWarmer.Outcome.SUPERSEDED;
		}
	}

	/**
	 * The faceted fields the reader holds values for, each in every locale it
	 * holds them in, in the order the reader names them. Read off the field
	 * names of the reader rather than the schema, since the schema names a
	 * dynamic field by a pattern and a localized field by every locale it
	 * declares, and only the reader knows which names and locales documents
	 * gave values under.
	 */
	private List<FacetedField> facetedFieldsOf(IndexReader reader) {
		var found = new LinkedHashSet<FacetedField>();
		for(var info : FieldInfos.getMergedFieldInfos(reader)) {
			if(info.getDocValuesType() == DocValuesType.NONE) {
				continue;
			}

			var parsed = FieldNames.parse(info.name);
			if(parsed == null
				|| !(FieldNames.VALUES.equals(parsed.suffix())
					|| FieldNames.HIERARCHY.equals(parsed.suffix()))) {
				continue;
			}

			var field = schema.getField(parsed.field())
				.or(() -> schema.getNestedField(parsed.field()).map(IndexSchema.NestedField::field));
			if(field.isEmpty() || !field.get().isFaceted()) {
				continue;
			}

			found.add(new FacetedField(parsed.field(), parsed.locale()));
		}

		return new ArrayList<>(found);
	}

	/**
	 * One field a warm prepares: a name a facet can be asked for, in one of
	 * the locales the reader holds it in.
	 *
	 * @param field
	 *   the name as a search names it, a dotted path for a field inside an
	 *   object
	 * @param locale
	 *   the locale the values are in, or {@code null} for a field that is the
	 *   same in every language
	 */
	private record FacetedField(String field, String locale) {
	}

	/**
	 * The fields whose folded dictionaries a warm builds: the ones the search
	 * settings suggest the values of, and the ones they read out of a search
	 * box. Empty without settings.
	 */
	private SetIterable<String> foldedFieldsOf(SearchSettings.Snapshot settings) {
		if(settings == null || settings.fields().isEmpty()) {
			return Sets.immutable.empty();
		}

		var fields = Sets.mutable.<String>empty();
		fields.addAllIterable(compileSuggestFields(settings).fields());
		for(var entry : compileValueDictionaries(settings).fields()) {
			fields.add(entry.name());
		}

		return fields;
	}

	/**
	 * What one search runs against Lucene, in both of the shapes the parts of
	 * answering need.
	 *
	 * @param documents
	 *   the compiled clauses, matching the documents of the search - what
	 *   facet scopes and value hits are built from
	 * @param hits
	 *   the query matching what the search answers with, one match per hit:
	 *   the same query as {@code documents} when hits are documents, the
	 *   matched values of the request's path when they are values, and the two
	 *   together where only the documents a {@code when} names answer with
	 *   their values. Ranking is not applied - see {@link #ranked}
	 */
	private record Assembled(
		org.apache.lucene.search.Query documents,
		org.apache.lucene.search.Query hits
	) {
	}

	/**
	 * Compile what a search runs, which is the one place that knows what its
	 * hits stand for. Everything that runs or counts a search goes through
	 * here - the search itself, relaxing it, and the scopes of its facets - so
	 * they all count the same unit.
	 *
	 * @param compiler
	 *   the compiler of the search, still pointed at its locale
	 * @param request
	 *   the request, read for what a hit stands for
	 * @param clauses
	 *   the clauses to compile - the search's own, or a facet's sideways scope
	 * @return
	 */
	private Assembled assemble(
		QueryCompiler compiler,
		SearchRequest request,
		ListIterable<Query> clauses
	) {
		var documents = parentsOnly(compiler.compile(clauses), compiler, clauses);
		if(request.hits() == null) {
			return new Assembled(documents, documents);
		}

		return new Assembled(
			documents,
			hitsOf(compiler, request, documents, clauses, false)
		);
	}

	/**
	 * Compile the query whose matches are the hits of a search that answers
	 * with values: every matching document's values, or - where the request
	 * says which documents expand - the values of those and the documents
	 * themselves for the rest.
	 *
	 * The two kinds of hit are matched by branches of one query, so a search
	 * that holds both still ranks and pages in a single pass. They can never
	 * both answer for one document: a document either satisfies {@code when},
	 * and is then only reachable through the join below it, or it does not,
	 * and is then a hit of its own.
	 *
	 * @param compiler
	 * @param request
	 *   the request, read for the path its hits are values of and for which
	 *   documents answer with them
	 * @param documents
	 *   the documents of the search, compiled - ranked or not, which is the
	 *   caller's to decide
	 * @param clauses
	 *   the clauses of the search, for the conditions they put on the values
	 * @param scores
	 *   whether each hit scores - see {@link #valueHits}. A document hit
	 *   scores what it scored as a document either way
	 * @return
	 */
	private org.apache.lucene.search.Query hitsOf(
		QueryCompiler compiler,
		SearchRequest request,
		org.apache.lucene.search.Query documents,
		ListIterable<Query> clauses,
		boolean scores
	) {
		var when = request.hits().when();
		if(when.isEmpty()) {
			return valueHits(compiler, request, documents, clauses, scores);
		}

		var expands = compiler.compile(when);

		var expanded = new BooleanQuery.Builder()
			.add(documents, scores ? BooleanClause.Occur.MUST : BooleanClause.Occur.FILTER)
			.add(expands, BooleanClause.Occur.FILTER)
			.build();

		var itself = new BooleanQuery.Builder()
			.add(documents, scores ? BooleanClause.Occur.MUST : BooleanClause.Occur.FILTER)
			.add(expands, BooleanClause.Occur.MUST_NOT)
			.build();

		return new BooleanQuery.Builder()
			.add(valueHits(compiler, request, expanded, clauses, scores), BooleanClause.Occur.SHOULD)
			.add(itself, BooleanClause.Occur.SHOULD)
			.build();
	}

	/**
	 * Compile the query whose matches are the value hits of a search: the
	 * values of one object field that belong to a matching document and that
	 * the search's {@code nested} clauses on the path asked for - every value
	 * of a matching document when they asked for nothing.
	 *
	 * @param compiler
	 * @param request
	 *   the request, read for the path its hits are values of and for whether
	 *   it orders by a field
	 * @param documents
	 *   the documents of the search, compiled - ranked or not, which is the
	 *   caller's to decide
	 * @param clauses
	 *   the clauses of the search, for the conditions they put on the values
	 * @param scores
	 *   whether each hit scores - what its document scored, joined down the
	 *   block, plus what the value itself scored under the clauses that rank
	 *   on the path. Off, everything only filters
	 * @return
	 */
	private org.apache.lucene.search.Query valueHits(
		QueryCompiler compiler,
		SearchRequest request,
		org.apache.lucene.search.Query documents,
		ListIterable<Query> clauses,
		boolean scores
	) {
		var path = request.hits().path();
		var everyDocument = request.hits().isEveryDocument();

		/*
		 * A page holding value hits beside document hits has to rank the two
		 * against each other, and only what their documents scored is a number
		 * both of them have. Adding what the value scored on top would put
		 * every expanded document above an equally relevant one that answered
		 * as itself - an ordering decided by how a result is displayed rather
		 * than by how well it matched.
		 */
		var valueScores = scores && everyDocument
			&& compiler.matchedValuesScore(path, clauses);

		/*
		 * Ordering by a field visits every match, which is the walk the
		 * clause naming the path is worth keeping for - see valuesOf.
		 */
		var keepPathClause = !request.sort().isEmpty();

		/*
		 * When every clause sits on the path, the join adds nothing: a value
		 * satisfying all of the conditions is itself the child that qualifies
		 * its document, so the values query alone matches the same values -
		 * and skips evaluating the conditions a second time from the document
		 * side, which is most of what a search that has to visit every value
		 * pays. With scores the join is what carries the document's score
		 * down, so it stays, and so it does where only some documents expand:
		 * dropping the join would drop the condition that picked them.
		 */
		if(!scores && everyDocument && onPathAlone(clauses, path)) {
			return compiler.compileMatchedValues(path, clauses, false, keepPathClause);
		}

		return new BooleanQuery.Builder()
			.add(
				new ToChildBlockJoinQuery(documents, nestedParents),
				scores ? BooleanClause.Occur.MUST : BooleanClause.Occur.FILTER
			)
			.add(
				compiler.compileMatchedValues(path, clauses, valueScores, keepPathClause),
				valueScores ? BooleanClause.Occur.MUST : BooleanClause.Occur.FILTER
			)
			.build();
	}

	/**
	 * Get whether clauses ask nothing of the documents of the index beyond
	 * what they ask of the values of one path - every one a {@code nested}
	 * clause on the path, or an {@code and} of such clauses, the same shapes
	 * whose conditions reach the values query. Any other clause narrows the
	 * documents in a way the values query does not carry, and an empty list
	 * asks nothing at all.
	 */
	private static boolean onPathAlone(ListIterable<Query> clauses, String path) {
		return clauses.allSatisfy(clause -> switch(clause) {
			case NestedQuery q -> q.path().equals(path);
			case AndQuery q -> onPathAlone(q.clauses(), path);
			default -> false;
		});
	}

	/**
	 * What ranking a search settled on: the query to hand Lucene, and whether
	 * its hits carry scores worth reporting.
	 *
	 * Scores are worth reporting when something in the search decided them,
	 * which a signal does even for a search whose clauses only narrow - a
	 * listing ranked by what sells is ordered by its scores and by nothing
	 * else.
	 */
	private record Ranked(org.apache.lucene.search.Query query, boolean scores) {
	}

	/**
	 * Apply what ranks a search to its assembled query.
	 *
	 * A signal multiplies the score, so it only says anything where the score
	 * is what orders results - a search sorting by a field of its own is
	 * ordered by that field, and reading doc values to build a number nothing
	 * looks at would be paid for nothing. Applied here rather than when the
	 * search is assembled, so that counting matches and counting facets -
	 * neither of which reads a score - are left with the plain query they can
	 * count fastest.
	 *
	 * For a search whose hits are values, the signals are applied to the
	 * documents and the block join is rebuilt to carry scores down: a hit then
	 * scores what its document scored - signals included - plus what the value
	 * itself scored under the clauses that rank on the path. Where only some
	 * documents answer with their values, a hit scores what its document
	 * scored and nothing else, so that the two kinds of hit on the page are
	 * ranked by the same number. A search where nothing scores keeps the plain
	 * query.
	 *
	 * @param compiler
	 * @param request
	 * @param assembled
	 * @param clauses
	 *   the clauses the search runs with, query and filters together
	 * @return
	 */
	private Ranked ranked(
		QueryCompiler compiler,
		SearchRequest request,
		Assembled assembled,
		ListIterable<Query> clauses
	) {
		var scores = request.query().anySatisfy(Query::scores);

		if(request.hits() == null) {
			var ranked = request.sort().isEmpty()
				? compiler.applySignals(assembled.hits(), request.signals())
				: assembled.hits();

			return new Ranked(ranked, scores || ranked != assembled.hits());
		}

		var documents = request.sort().isEmpty()
			? compiler.applySignals(assembled.documents(), request.signals())
			: assembled.documents();
		scores = scores || documents != assembled.documents();

		return new Ranked(
			scores
				? hitsOf(compiler, request, documents, clauses, true)
				: assembled.hits(),
			scores
		);
	}

	/**
	 * Get the second pass a search runs, or {@code null} when it runs none.
	 *
	 * A rescore reorders what relevance ranked, so a search ordered by a field
	 * of its own has nothing for it to reorder - the same rule the signals
	 * follow. A search continuing from a key is past the window: its position
	 * names a place in the order the first pass ranked, and reordering the
	 * results around it would answer from an order that key never named.
	 */
	private static Rescore rescoring(SearchRequest request) {
		if(request.rescore() == null
			|| !request.sort().isEmpty()
			|| request.after() != null
			|| request.before() != null)
		{
			return null;
		}

		return request.rescore();
	}

	/**
	 * The page Lucene ranked, and where its rescored window ended.
	 */
	private record Window(TopDocs topDocs, SortKey end) {
	}

	/**
	 * Rank a page of results, reordering the best of them when the search asked
	 * for a second pass.
	 *
	 * @param searcher
	 * @param compiler
	 *   the compiler that compiled the search, still pointed at its locale
	 * @param ranked
	 *   what ranks the search, already applied to its query
	 * @param rescore
	 *   the second pass, or {@code null} for none
	 * @param sort
	 *   the order to return results in, {@code null} for the best matches first
	 * @param wanted
	 *   how many results to rank, the whole window when there is a second pass
	 * @param position
	 *   the hit to continue from, or {@code null} to start at the beginning
	 * @param backwards
	 *   if the results are the ones before the position rather than after it
	 * @return
	 * @throws IOException
	 */
	private Window rank(
		IndexSearcher searcher,
		QueryCompiler compiler,
		Ranked ranked,
		Rescore rescore,
		Sort sort,
		int wanted,
		SortKey position,
		boolean backwards
	) throws IOException {
		var topDocs = topDocs(
			searcher,
			ranked.query(),
			sort,
			wanted,
			position,
			backwards,
			ranked.scores()
		);

		if(rescore == null || topDocs.scoreDocs.length == 0) {
			return new Window(topDocs, null);
		}

		/*
		 * Read before the second pass reorders the window. Lucene can only
		 * resume from a position in the order it ranked, so the results below
		 * the window are reached from where the first pass left off - which the
		 * rescored order no longer holds anywhere.
		 */
		var end = topDocs.scoreDocs.length < wanted
			? null
			: SortKeys.keyOf(topDocs.scoreDocs[topDocs.scoreDocs.length - 1], false);

		return new Window(
			QueryRescorer.rescore(
				searcher,
				topDocs,
				compiler.compileRescore(rescore.boost(), rescore.signals()),
				rescore.weight(),
				topDocs.scoreDocs.length
			),
			end
		);
	}

	/**
	 * Keep a query to the documents of the index, for a query whose clauses
	 * are no longer at hand to be read.
	 *
	 * @param query
	 * @return
	 */
	private org.apache.lucene.search.Query parentsOnly(org.apache.lucene.search.Query query) {
		return parentsOnly(query, null, null);
	}

	/**
	 * Keep a query to the documents of the index. The values of object fields
	 * are Lucene documents too, and anything that matches broadly - listing
	 * the index, an exclusion - would otherwise answer with them as hits of
	 * their own.
	 *
	 * Left off where the clauses say the query already matches nothing else,
	 * because walking the documents of the index beside a search costs a step
	 * per hit it never rules out - and a condition on a field of the index is
	 * something no value of an object field can satisfy.
	 *
	 * @param query
	 * @param compiler
	 *   the compiler that compiled the query, or {@code null} to keep the
	 *   query to documents whatever it holds
	 * @param clauses
	 *   the clauses the query was compiled from, read to tell whether it can
	 *   match anything but documents
	 * @return
	 */
	private org.apache.lucene.search.Query parentsOnly(
		org.apache.lucene.search.Query query,
		QueryCompiler compiler,
		ListIterable<se.l4.exofind.engine.query.Query> clauses
	) {
		if(!schema.hasNestedFields()) {
			return query;
		}

		if(compiler != null && compiler.matchesDocumentsOnly(clauses)) {
			return query;
		}

		return new BooleanQuery.Builder()
			.add(query, BooleanClause.Occur.MUST)
			.add(NestedDocuments.parentsFilter(nestedParents), BooleanClause.Occur.FILTER)
			.build();
	}

	/**
	 * Read the stored fields of a whole page of results at once.
	 *
	 * Stored fields arrive compressed in blocks holding many documents, and
	 * the reader keeps only the block it last decompressed. Read hit by hit in
	 * the order the page ranks them, hits land in no particular block order
	 * and a block is decompressed again for every hit that returns to it -
	 * which is why the page is read here, in one pass, however many times its
	 * documents are needed afterwards. The reads go through the document
	 * cache, which is what keeps a page that was read recently from being
	 * decompressed again at all.
	 *
	 * @param searcher
	 *   the searcher the ids belong to
	 * @param docIds
	 *   Lucene ids of the documents of the page, in any order
	 * @param names
	 *   the stored fields to read, or {@code null} for all of them
	 * @return
	 *   the documents, keyed by Lucene id
	 * @throws IOException
	 */
	private IntObjectMap<org.apache.lucene.document.Document> readStored(
		IndexSearcher searcher,
		int[] docIds,
		Set<String> names
	) throws IOException {
		/*
		 * Read in id order rather than in the order the page shows them, so
		 * that hits sharing a block are read while it is the block the reader
		 * has decompressed.
		 */
		var ordered = docIds.clone();
		Arrays.sort(ordered);

		var storedFields = searcher.storedFields();
		var reader = searcher.getIndexReader();
		var documents = IntObjectMaps.mutable
			.<org.apache.lucene.document.Document>ofInitialCapacity(ordered.length);
		for(var docId : ordered) {
			var stored = documentCache.read(searcher, storedFields, docId, names);
			SignalValues.fill(schema, reader, docId, stored, names);
			documents.put(docId, stored);
		}

		return documents;
	}

	/**
	 * Read the documents of the nested lists' values for a page of documents,
	 * for reads that have no copy of the document to answer from.
	 *
	 * Every stored field of a child is read: a child holds nothing but its own
	 * value's fields, and the paths of a list whose name holds a wildcard are
	 * names documents gave, which nothing could enumerate up front.
	 *
	 * @param searcher
	 * @param docIds
	 *   Lucene ids of the documents to read children for
	 * @param paths
	 *   which nested lists are needed, asked with concrete paths
	 * @return
	 *   the children per document, keyed by Lucene id and grouped by path in
	 *   block order - the order the document gave the values in
	 * @throws IOException
	 */
	private IntObjectMap<MapIterable<String, ListIterable<org.apache.lucene.document.Document>>> readChildren(
		IndexSearcher searcher,
		int[] docIds,
		Predicate<String> paths
	) throws IOException {
		var ids = MatchedChildren.children(searcher, nestedParents, paths, docIds);

		var result = IntObjectMaps.mutable
			.<MapIterable<String, ListIterable<org.apache.lucene.document.Document>>>ofInitialCapacity(ids.size());
		var storedFields = searcher.storedFields();
		for(var pair : ids.keyValuesView()) {
			var byPath = Maps.mutable
				.<String, ListIterable<org.apache.lucene.document.Document>>empty();
			for(var pathPair : pair.getTwo().keyValuesView()) {
				var docs = Lists.mutable.<org.apache.lucene.document.Document>empty();
				var iterator = pathPair.getTwo().intIterator();
				while(iterator.hasNext()) {
					docs.add(documentCache.read(searcher, storedFields, iterator.next(), null));
				}

				byPath.put(pathPair.getOne(), docs);
			}

			result.put(pair.getOne(), byPath);
		}

		return result;
	}

	/**
	 * Read the stored fields of the hits of a value page that stand for
	 * values, for a page read without copies of the documents - the value a
	 * hit answers with is then read out of the hit's own document.
	 *
	 * @param searcher
	 * @param locations
	 *   where each value hit sits, which is what tells a hit standing for a
	 *   value from a document answering as itself
	 * @param docIds
	 *   Lucene ids of the hits of the page
	 * @return
	 *   the documents of the value hits, keyed by Lucene id
	 * @throws IOException
	 */
	private IntObjectMap<org.apache.lucene.document.Document> readValueDocuments(
		IndexSearcher searcher,
		IntObjectMap<MatchedChildren.Location> locations,
		int[] docIds
	) throws IOException {
		var ordered = docIds.clone();
		Arrays.sort(ordered);

		var storedFields = searcher.storedFields();
		var result = IntObjectMaps.mutable.<org.apache.lucene.document.Document>empty();
		for(var docId : ordered) {
			if(locations.get(docId) == null) {
				continue;
			}

			result.put(docId, documentCache.read(searcher, storedFields, docId, null));
		}

		return result;
	}

	/**
	 * Highlight the page of results a search brings back.
	 *
	 * @param searcher
	 * @param compiler
	 *   the compiler that compiled the search, still pointed at its locale
	 * @param targets
	 *   the fields the search asked to highlight, already resolved, never empty
	 * @param request
	 * @param hitsPath
	 *   name of the object field whose values are the hits, or {@code null}
	 *   when the hits are documents. On a value page the fragments are cut
	 *   per value, from the conditions the search put on the values
	 * @param docIds
	 *   Lucene ids of the hits of the page, in page order
	 * @param stored
	 *   the stored fields of those hits, read by
	 *   {@link #readStored(IndexSearcher, int[], Set)} - or by
	 *   {@link #readValueDocuments} on a value page, where a hit standing for
	 *   a document has no entry and answers with no fragments
	 * @return
	 *   one map per hit of the page, in page order - or {@code null} when the
	 *   search holds nothing that ranks, which every hit answers with no
	 *   fragments
	 * @throws IOException
	 */
	private ListIterable<ImmutableMap<String, ImmutableList<String>>> highlight(
		IndexSearcher searcher,
		QueryCompiler compiler,
		ListIterable<Highlighter.Target> targets,
		SearchRequest request,
		String hitsPath,
		int[] docIds,
		IntObjectMap<org.apache.lucene.document.Document> stored
	) throws IOException {
		var scoring = hitsPath == null
			? compiler.compileScoring(request.query())
			: compiler.compileValueScoring(hitsPath, request.query());
		if(scoring == null) {
			return null;
		}

		return new Highlighter(
			searcher,
			targets,
			stored,
			schema.isHighlightingInPostings()
		).highlight(scoring, docIds);
	}

	/**
	 * Start recording which documents change, so that a copy of this index
	 * taken from here on can be caught up by reading the recorded documents
	 * again. Every write records the primary keys it touches into the returned
	 * {@link ChangeLog}, including the keys a delete by query resolves to, and
	 * the log is persisted and pushed with every commit - a node that takes
	 * this index over resumes the same log rather than starting blind.
	 *
	 * <p>Tracking already underway is returned as it is - including tracking
	 * this instance took up on its own, which it does whenever it opens for
	 * writing over a copy holding a log. It ends with
	 * {@link #endChangeTracking()} and does not survive {@link #close()};
	 * what was committed of the log does, and is resumed by the next call
	 * here.
	 *
	 * <p>The log is this instance's, and an instance that pulls replaces it
	 * with the one the pull brought. A caller that spans a pull has to ask
	 * again rather than hold on to what it was given, or it snapshots a log
	 * nothing records into.
	 *
	 * @return
	 *   the log the writes record into
	 * @throws IndexNoPrimaryKeyException
	 *   if the definition declares no primary key, without which a change
	 *   cannot be named
	 * @throws IndexSourceNotKeptException
	 *   if the index keeps no copy of its documents, without which the keys a
	 *   delete by query takes cannot be read
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer
	 * @throws IndexClosedException
	 *   if this instance has been closed
	 * @throws IndexOutOfDateException
	 *   if the index has not been pulled yet
	 * @throws IOException
	 *   if a log persisted by an earlier writer could not be read back
	 */
	public ChangeLog beginChangeTracking() throws IOException {
		syncLock.writeLock().lock();
		try {
			checkModifiable();

			primaryKeyField();
			if(!schema.isSourceStored()) {
				throw new IndexSourceNotKeptException(id);
			}

			if(changeLog != null) {
				return changeLog;
			}

			var file = localPath.resolve(CHANGES_FILE);
			this.changeLog = Files.exists(file)
				? ChangeLog.load(file)
				: new ChangeLog();

			return changeLog;
		} finally {
			syncLock.writeLock().unlock();
		}
	}

	/**
	 * Stop recording which documents change and drop what has been recorded,
	 * locally and - with the next commit - from the remote. Safe to call when
	 * nothing tracks.
	 *
	 * @throws IOException
	 *   if the persisted log could not be removed, in which case tracking has
	 *   still ended
	 */
	public void endChangeTracking() throws IOException {
		syncLock.writeLock().lock();
		try {
			this.changeLog = null;
			Files.deleteIfExists(localPath.resolve(CHANGES_FILE));
		} finally {
			syncLock.writeLock().unlock();
		}
	}

	/**
	 * Get the log writes are being recorded into, empty while nothing tracks.
	 */
	public Optional<ChangeLog> getChangeLog() {
		return Optional.ofNullable(changeLog);
	}

	/**
	 * Hold every write to the contents still until the returned hold is
	 * closed. Writes already underway finish first - this call waits for them
	 * - and new ones wait at the gate rather than failing, so a caller sees
	 * added latency and nothing else.
	 *
	 * <p>Searches, commits and pushes are not held; the holder itself may
	 * commit. Meant for the moment a caught-up copy takes over, where the
	 * change log has to stay empty while the switch is made.
	 *
	 * @return
	 *   the hold, which the caller closes to let writes continue
	 */
	public WriteHold holdWrites() {
		var lock = writeGate.writeLock();
		lock.lock();
		return lock::unlock;
	}

	/**
	 * Pass the write gate before making a change, so that a caller can settle
	 * what it writes where no {@link #holdWrites() hold} can come between the
	 * two. Waits at the gate the way a write does, and the write the caller
	 * then makes passes it again without waiting.
	 *
	 * <p>What this is for is the generation an index name answers from: a
	 * caller that resolves the name and then writes can have the name start
	 * answering from another generation in between, and its write lands in the
	 * generation that was replaced. Resolving again inside the gate settles
	 * it, because a promote is made under a hold.
	 *
	 * @return
	 *   the entry, which the caller closes when the change is made
	 */
	public WriteHold enterWrite() {
		var lock = writeGate.readLock();
		lock.lock();
		return lock::unlock;
	}

	/**
	 * What {@link #holdWrites()} and {@link #enterWrite()} hand the caller:
	 * closing it lets writes continue, or gives the gate up again. Close once,
	 * from the thread that took it.
	 */
	public interface WriteHold extends AutoCloseable {
		@Override
		void close();
	}

	/**
	 * Record every document a query is about to remove into the change log.
	 * Reads the keys from the stored copies of the documents, seeing
	 * everything written so far whether committed or not.
	 *
	 * @param documents
	 *   the compiled query, matching documents of the index only
	 * @throws IndexSourceNotKeptException
	 *   if a matched document was indexed while the index kept no copy, where
	 *   its key can no longer be read - nothing is recorded or removed
	 * @throws IOException
	 */
	private void recordMatches(
		ChangeLog log,
		org.apache.lucene.search.Query documents
	) throws IOException {
		var field = primaryKeyField();
		var encounter = new IndexEncounterImpl(schema.getResources(), schema.isHighlightingInPostings());
		encounter.updateLocale(DEFAULT_LOCALE_SUPPORT);
		encounter.updateValue(field.getName(), field.getDef());

		synchronized(mergeLock) {
			/*
			 * Reopened whether or not it is stale: what is remembered beside
			 * the reader cannot answer a query, so the reader alone has to
			 * hold everything written so far.
			 */
			refreshMergeReader();

			var searcher = new IndexSearcher(mergeReader);
			var docIds = searcher.search(
				documents,
				new CollectorManager<CollectDocIds, MutableIntList>() {
					@Override
					public CollectDocIds newCollector() {
						return new CollectDocIds();
					}

					@Override
					public MutableIntList reduce(Collection<CollectDocIds> collectors) {
						var all = IntLists.mutable.empty();
						for(var collector : collectors) {
							all.addAll(collector.docIds);
						}
						return all;
					}
				}
			);

			var storedFields = mergeReader.storedFields();
			var wanted = Set.of(FieldNames.SOURCE);
			for(var i = 0; i < docIds.size(); i++) {
				var stored = storedFields.document(docIds.get(i), wanted);
				var source = stored.getBinaryValue(FieldNames.SOURCE);
				if(source == null) {
					/*
					 * Indexed while the index kept nothing, so which key the
					 * removal takes cannot be said - and a log that is missing
					 * a key is worse than a delete that is refused.
					 */
					throw new IndexSourceNotKeptException(id);
				}

				var decoded = DocumentSource.decode(source, field.getName()::equals);
				var term = field.getType()
					.createPrimaryKeyTerm(encounter, decoded.get(field.getName()));
				log.record(term.bytes());
			}
		}
	}

	/**
	 * Gathers the id of every matching document, for reading their stored
	 * fields once the search is done.
	 */
	private static final class CollectDocIds implements Collector {
		private final MutableIntList docIds = IntLists.mutable.empty();

		@Override
		public LeafCollector getLeafCollector(LeafReaderContext context) {
			var base = context.docBase;
			return new LeafCollector() {
				@Override
				public void setScorer(Scorable scorer) {
				}

				@Override
				public void collect(int doc) {
					docIds.add(base + doc);
				}
			};
		}

		@Override
		public ScoreMode scoreMode() {
			return ScoreMode.COMPLETE_NO_SCORES;
		}
	}

	/**
	 * Write what has been indexed into a Lucene commit and push it to the
	 * remote, which is what makes it searchable here and elsewhere.
	 *
	 * @throws IndexReadonlyException
	 *   if this node is not the indexer. Only the indexer writes, so there is
	 *   nothing here to commit and the caller has to reach the node that has it
	 * @throws IOException
	 */
	public void commit() throws IOException {
		if(isReadOnly()) {
			throw new IndexReadonlyException(id);
		}

		commitChanges(PushReason.HELD);
	}

	/**
	 * Commit and push whatever this instance holds, without asking whether the
	 * node may still write. Closing goes through here, as an index that is on
	 * its way out is committed for the state it was opened in rather than the
	 * one the node is in now.
	 *
	 * @param reason
	 *   why the push that follows the commit is being made, which is what
	 *   decides whether the node having stopped holding the index stops it -
	 *   see {@link PushReason}
	 */
	private void commitChanges(PushReason reason) throws IOException {
		this.syncLock.writeLock().lock();
		try {
			if(this.writer == null) {
				return;
			}

			if(isLost(this.writer)) {
				/*
				 * Closed by a merge or a write that failed since the last
				 * commit. A commit through it throws AlreadyClosedException on
				 * every attempt.
				 */
				dropLostWriter(null);
				throw new IndexOutOfDateException(id, state);
			}

			logger.atDebug().addKeyValue("index", id).log("Committing index");

			/*
			 * Saved before the Lucene commit, while the write lock keeps every
			 * write path out, so the file always covers at least the changes
			 * the commit carries - and the push that follows uploads both.
			 */
			var log = this.changeLog;
			if(log != null) {
				log.save(localPath.resolve(CHANGES_FILE));
			}

			/*
			 * A commit that carries changes is the next one in the sequence,
			 * and the sequence is recorded in the commit itself so that every
			 * copy that opens it learns where it stands. Read under the write
			 * lock, the same as below: every write path holds the read lock,
			 * so nothing lands between deciding this and the commit. A commit
			 * made for finished merges carries the sequence of the last one
			 * that changed something, so it moves nothing.
			 */
			var advancing = this.modifications != this.committedModifications;
			try {
				if(advancing) {
					writer.setLiveCommitData(
						Map.of(COMMIT_SEQUENCE_KEY, Long.toString(commitSequence + 1)).entrySet()
					);
				}

				writer.commit();
			} catch(IOException | RuntimeException e) {
				if(isLost(writer)) {
					dropLostWriter(e);
				}

				throw e;
			}

			/*
			 * Read while the write lock is held, so nothing can be recording a
			 * change at the same time: everything counted so far is in the
			 * commit, and anything counted after it is what tells the push that
			 * the index has moved on since.
			 */
			this.committedModifications = this.modifications;

			/*
			 * The version that created an index is settled by its first commit
			 * and never changes after it, so this is both the earliest and the
			 * only time it has to be worked out on the node doing the writing.
			 */
			if(luceneCreatedMajor.isEmpty()) {
				refreshLuceneCompatibility();
			}

			this.reader = DirectoryReader.open(writer);

			this.searcherManager.refreshLatest(newSearcher(reader));
			facetWarmer.warm(this);

			/*
			 * Said to be visible only once the searcher holds it, so a search
			 * that read the sequence and then took a searcher has at least the
			 * commit the sequence names.
			 */
			if(advancing) {
				this.commitSequence++;
				signalCommitSequence();
			}

			/*
			 * Everything remembered is in the commit, so the next partial
			 * update opens a reader that holds it rather than being told about
			 * it a document at a time.
			 */
			closeMergeReader();
		} finally {
			this.syncLock.writeLock().unlock();
		}

		this.syncLock.readLock().lock();
		try {
			sync(reason);
		} finally {
			this.syncLock.readLock().unlock();
		}
	}

	/**
	 * Wait until no {@link #holdWrites() hold} is up, and refuse every write
	 * from then on.
	 *
	 * <p>A hold is how a promote makes sure that no write lands in the
	 * generation it replaces. The hold is on this instance, and the open
	 * cache can evict the instance while the hold is up. The next write to
	 * the generation then opens a new instance, and the open closes this one
	 * first. Without this wait the new instance opens at once and takes the
	 * write through a gate that nothing holds, so the write lands in the
	 * replaced generation after the promote.
	 *
	 * <p>Writes already underway finish first. A writer waiting at the gate
	 * then finds the instance closing and is refused.
	 *
	 * <p>A thread that is inside the gate of this instance itself does not
	 * wait, as it would wait for itself.
	 */
	private void awaitHold() {
		if(writeGate.getReadHoldCount() > 0) {
			return;
		}

		var gate = writeGate.writeLock();
		gate.lock();
		try {
			syncLock.writeLock().lock();
			try {
				closing = true;
			} finally {
				syncLock.writeLock().unlock();
			}
		} finally {
			gate.unlock();
		}
	}

	/**
	 * Stop pulling and wait for the pull that is running. A pull downloads
	 * into the local directory, records the synchronization there and removes
	 * the files the pulled manifest does not name. The next instance of the
	 * same generation pulls into that directory as soon as the close returns,
	 * and two pulls of one directory download into the same paths and write
	 * their own manifest over each other.
	 *
	 * <p>The sync is told to stop before the wait, so the pull returns after
	 * the file it is downloading instead of after the whole index. It leaves
	 * downloaded files behind, and the next pull checks those against the
	 * manifest it applies.
	 */
	private void awaitPull() {
		syncLock.writeLock().lock();
		try {
			closing = true;
		} finally {
			syncLock.writeLock().unlock();
		}

		/*
		 * Told outside the lock: a pull holds no lock of the index while it
		 * transfers, and it has to see this before the wait below can end.
		 */
		sync.stopPulling();

		syncLock.writeLock().lock();
		try {
			while(pulling) {
				pullDone.await();
			}
		} catch(InterruptedException e) {
			/*
			 * The close continues, as it has to release the directory and the
			 * Lucene lock on it. A pull that is still running has been told to
			 * stop, so it writes no manifest and removes nothing.
			 */
			Thread.currentThread().interrupt();

			logger.atWarn()
				.addKeyValue("index", id)
				.log("Interrupted while waiting for a pull to stop, closing the index anyway");
		} finally {
			syncLock.writeLock().unlock();
		}
	}

	public void close() throws IOException {
		close(true);
	}

	/**
	 * Close this index, optionally without committing and pushing pending
	 * changes. Skipping the commit is used when the index is about to be
	 * deleted and its local changes are of no interest.
	 *
	 * Closing is final for this instance and safe to repeat. Operations that
	 * arrive after the close fail with {@link IndexClosedException} - the
	 * index itself is opened again by asking {@link se.l4.exofind.engine.Indexes}
	 * for it anew.
	 *
	 * <p>An interrupt of the calling thread does not stop the commit, the push
	 * or the teardown. The close finishes them and returns with the interrupt
	 * still set.
	 *
	 * @param commit
	 *   whether to commit and push what this instance holds before it goes.
	 *   Nothing is pushed for an index the node lost rather than handed over,
	 *   see {@link #revokeWriting()}. Without a commit, or for a lost index,
	 *   what was not committed is dropped rather than left on disk as a local
	 *   commit
	 * @throws IOException
	 *   if the commit or the push failed. The index is closed either way, so
	 *   that the directory and the lock on it are released; what the commit
	 *   would have carried is lost with the instance
	 */
	public void close(boolean commit) throws IOException {
		if(getState() == IndexState.CLOSED) {
			return;
		}

		awaitHold();

		/*
		 * Before the commit and the teardown: a pull writes into the local
		 * directory, and the next instance starts pulling into that directory
		 * as soon as this close returns.
		 */
		awaitPull();

		/*
		 * Stopped before the last commit rather than after it, so that a commit
		 * of its own can not be starting while the index is being torn down.
		 */
		this.commitManager.close();

		/*
		 * Lucene writes through channels that an interrupt closes, and a write
		 * that fails that way is a tragic event: the writer rolls back and
		 * drops every change it did not commit. Closes run on threads that are
		 * interrupted, as Indexes.close shuts down the executors that run the
		 * closes of a load and a handover. The commit, the push and the
		 * teardown thus run on a thread of their own that nothing interrupts.
		 */
		var failed = runUninterrupted("index-close-", () -> flushAndTearDown(commit));

		/*
		 * Nothing is left for the background work to do, and the thread running
		 * it would otherwise keep this index alive.
		 */
		this.maintenanceExecutor.shutdownNow();

		if(failed != null) {
			throw failed;
		}
	}

	/**
	 * Commit and push what this instance holds when {@code commit} asks for
	 * it, and then release the readers, the writer and the directory. Part of
	 * {@link #close(boolean)}, after the pull and the commit manager have
	 * stopped.
	 *
	 * @return
	 *   the failure of the commit or the push, or {@code null}. The teardown
	 *   runs either way, so the failure is returned for the close to report
	 * @throws IOException
	 *   if the teardown failed
	 */
	private IOException flushAndTearDown(boolean commit) throws IOException {
		/*
		 * An index the node lost without handing it over pushes nothing on the
		 * way out either: a successor may already be writing it, and what is
		 * only here was given up when the claim went. Closing then just lets
		 * the directory go.
		 */
		IOException failed = null;
		if(commit && mayPush()) {
			try {
				this.commitChanges(PushReason.HANDOVER);
			} catch(IOException | RuntimeException e) {
				/*
				 * The commit is not what the close is for. Lucene closes a
				 * writer of its own accord when one of its writes fails, and
				 * that writer still holds the directory and the lock on it,
				 * which this node would keep for as long as it runs. Everything
				 * is torn down first and the failure reported after.
				 */
				failed = e instanceof IOException io
					? io
					: new IOException("Could not commit before closing; " + e.getMessage(), e);
			}
		}

		this.syncLock.writeLock().lock();
		try {
			if(state != IndexState.CLOSED) {
				/*
				 * Marked before anything is torn down, so operations that
				 * arrive from here on see a closed instance.
				 */
				state = IndexState.CLOSED;

				/*
				 * Readers are closed before the writer they may have been opened
				 * from, and the searcher manager owns every reader that has been
				 * handed out, so it goes first.
				 */
				this.searcherManager.close();
				closeMergeReader();

				if(this.reader != null) {
					this.reader.close();
					this.reader = null;
				}

				if(this.writer != null) {
					if(commit && mayPush()) {
						/*
						 * Writes are refused from the start of the close, so
						 * the commit above holds every acknowledged change.
						 * Lucene commits on close, which keeps only the merges
						 * that finished after it.
						 */
						this.writer.close();
					} else {
						/*
						 * Nothing here may reach the remote, and a commit left
						 * on disk would. The next instance opens the newest
						 * local commit when the remote has not moved, so it
						 * would serve, and later push, what was given up.
						 */
						this.writer.rollback();
					}

					this.writer = null;
					this.snapshots = null;
				}

				if(this.directory != null) {
					this.directory.close();
					this.directory = null;
				}
			}
		} finally {
			this.syncLock.writeLock().unlock();
		}

		return failed;
	}

	/**
	 * Run a task on a new thread and wait for it to end. An interrupt of the
	 * calling thread does not end the wait and does not reach the task. It
	 * stays set on the calling thread when this returns.
	 *
	 * @param threadPrefix
	 *   the start of the name of the thread, which the id of this index ends
	 * @param task
	 *   the task, which takes no lock the calling thread holds
	 * @return
	 *   what the task returned
	 * @throws IOException
	 *   if the task threw it
	 */
	private <T> T runUninterrupted(String threadPrefix, Callable<T> task) throws IOException {
		var future = new FutureTask<>(task);
		var thread = new Thread(future, threadPrefix + id);
		thread.setDaemon(true);
		thread.start();

		var interrupted = false;
		try {
			while(true) {
				try {
					return future.get();
				} catch(InterruptedException e) {
					interrupted = true;
				} catch(ExecutionException e) {
					switch(e.getCause()) {
						case IOException io -> throw io;
						case RuntimeException re -> throw re;
						case Error error -> throw error;
						default -> throw new IOException(e.getCause());
					}
				}
			}
		} finally {
			if(interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}
}
