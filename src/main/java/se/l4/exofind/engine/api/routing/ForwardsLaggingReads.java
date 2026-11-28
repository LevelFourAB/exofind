package se.l4.exofind.engine.api.routing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a read that takes a freshness token, so that a node that is behind
 * the token passes the read to the writer of the index instead of waiting.
 *
 * <p>{@code FreshnessForwardFilter} reads the token from the
 * {@code freshness.atLeast} property of the body and from the freshness
 * header, the same places the endpoint reads it. Put it on each endpoint that
 * resolves its index through {@code FreshnessWaiter.await}.
 * {@code RoutingCoverageTest} holds each endpoint that can answer
 * {@code search:freshness:unavailable} to carry it.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ForwardsLaggingReads {
}
