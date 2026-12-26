/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Red Hat Inc. and Hibernate Authors
 */
package org.hibernate.query.sqm.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.hibernate.LockOptions;
import org.hibernate.query.spi.QueryInterpretationCache;
import org.hibernate.query.spi.QueryParameterBinding;
import org.hibernate.query.sqm.SqmBindableType;
import org.hibernate.query.sqm.spi.InterpretationsKeySource;
import org.hibernate.query.sqm.tree.SqmStatement;
import org.hibernate.type.BasicType;
import org.hibernate.type.BindableType;

import static org.hibernate.query.sqm.internal.SqmUtil.getExpandedSize;

/**
 * @author Steve Ebersole
 */
public final class SqmInterpretationsKey implements QueryInterpretationCache.Key {

	public static SqmInterpretationsKey createInterpretationsKey(InterpretationsKeySource keySource) {
		final var boundCollections = isCacheable( keySource ) ? boundCollections( keySource ) : null;
		if ( boundCollections != null ) {
			final Object query = keySource.getQueryStringCacheKey();
			final int queryHashCode =
					query instanceof SqmStatement<?> statement
							? statement.cacheHashCode()
							: query.hashCode();
			return new SqmInterpretationsKey(
					query,
					keySource.unnamedParameterIndices(),
					31 * queryHashCode + boundCollections.hashCode(),
					keySource.getResultType(),
					keySource.getQueryOptions().getLockOptions(),
					memoryEfficientDefensiveSetCopy( keySource.getLoadQueryInfluencers().getEnabledFetchProfileNames() ),
					boundCollections,
					keySource.getLoadQueryInfluencers().getTemporalIdentifier() != null
			);
		}
		else {
			return null;
		}
	}

	@Nullable
	private static List<BoundCollection> boundCollections(InterpretationsKeySource keySource) {
		if ( !keySource.hasMultiValuedParameterBindingsChecker().getAsBoolean() ) {
			return List.of();
		}
		final var factory = keySource.getLoadQueryInfluencers().getSessionFactory();
		final List<BoundCollection> collections = new ArrayList<>();
		keySource.getQueryParameterBindings().visitBindings( (parameter, binding) -> {
			if ( parameter.allowsMultiValuedBinding() ) {
				collections.add( isTranslatedBySizeAndType( binding )
						? new BoundCollection( getExpandedSize( binding, factory ), binding.getBindType() )
						: null );
			}
		} );
		return collections.contains( null ) ? null : collections;
	}

	private static boolean isTranslatedBySizeAndType(QueryParameterBinding<?> binding) {
		return binding.isMultiValued()
			&& binding.getBindType() instanceof SqmBindableType<?> bindType
			&& bindType.getSqmType() instanceof BasicType<?> basicType
			&& !isCastToSizeOfValue( basicType );
	}

	private static boolean isCastToSizeOfValue(BasicType<?> basicType) {
		return basicType.getJdbcType().isDecimal();
	}

	private record BoundCollection(int expandedSize, BindableType<?> type) {
	}

	private static Collection<String> memoryEfficientDefensiveSetCopy(final Set<String> set) {
		if ( set == null ) {
			return null;
		}
		else {
			return switch ( set.size() ) {
				case 0 -> null;
				case 1 -> Set.of( set.iterator().next() );
				case 2 -> {
					final var iterator = set.iterator();
					yield Set.of( iterator.next(), iterator.next() );
				}
				default -> Set.copyOf( set );
			};
		}
	}

	private static boolean isCacheable(InterpretationsKeySource keySource) {
		assert keySource.getQueryOptions().getAppliedGraph() != null;

		// for now at least, skip caching Criteria-based plans
		// - especially wrt parameters atm; this works with HQL because the
		// parameters are part of the query string; with Criteria, they're not.
		return keySource.isQueryPlanCacheable()
			&& keySource.getQueryOptions().isLimitInMemoryEnabled() != Boolean.TRUE
				// At the moment we cannot cache query plan if there is filter enabled.
			&& !keySource.getLoadQueryInfluencers().hasEnabledFilters()
				// At the moment we cannot cache query plan if it has an entity graph
			&& keySource.getQueryOptions().getAppliedGraph().getSemantic() == null;
	}

	public static QueryInterpretationCache.Key generateNonSelectKey(InterpretationsKeySource keyDetails) {
		// todo (6.0) : do we want to cache non-select plans?  If so, what requirements?
		//		- very minimum is that it be a "simple" (non-multi-table) statement
		//
		// for now... no caching of non-select plans
		return null;
	}

	private final Object query;
	private final int @Nullable [] unnamedParameterIndices;
	private final Class<?> resultType;
	private final LockOptions lockOptions;
	private final Collection<String> enabledFetchProfiles;
	private final List<BoundCollection> boundCollections;
	private final boolean historical;
	private final int hashCode;

	private SqmInterpretationsKey(
			Object query,
			int @Nullable [] unnamedParameterIndices,
			int hashCode,
			Class<?> resultType,
			LockOptions lockOptions,
			Collection<String> enabledFetchProfiles,
			List<BoundCollection> boundCollections,
			boolean historical) {
		this.historical = historical;
		assert query.getClass() == String.class || query instanceof SqmStatement<?>;
		this.query = query;
		this.unnamedParameterIndices = unnamedParameterIndices;
		this.hashCode = hashCode;
		this.resultType = resultType;
		this.lockOptions = lockOptions;
		this.enabledFetchProfiles = enabledFetchProfiles;
		this.boundCollections = boundCollections;
	}

	@Override
	public QueryInterpretationCache.Key prepareForStore() {
		return new SqmInterpretationsKey(
				query,
				unnamedParameterIndices,
				hashCode,
				resultType,
				// Since lock options might be mutable, we need a copy for the cache key
				lockOptions.makeDefensiveCopy(),
				enabledFetchProfiles,
				boundCollections,
				historical
		);
	}

	@Override
	public String getQueryString() {
		return query instanceof String ? (String) query : null;
	}

	@Override
	public boolean equals(Object other) {
		if ( this == other ) {
			return true;
		}
		if ( !(other instanceof SqmInterpretationsKey that)) {
			return false;
		}
		return this.hashCode == that.hashCode //check this first as some other checks are expensive
			&& ( query.getClass() == String.class
				? query.equals( that.query )
				: ((SqmStatement<?>) query).isCompatible( that.query ) )
			&& Arrays.equals( this.unnamedParameterIndices, that.unnamedParameterIndices )
			&& Objects.equals( this.resultType, that.resultType )
			&& Objects.equals( this.lockOptions, that.lockOptions )
			&& Objects.equals( this.enabledFetchProfiles, that.enabledFetchProfiles )
			&& this.boundCollections.equals( that.boundCollections )
			&& this.historical == that.historical;
	}

	@Override
	public int hashCode() {
		return hashCode;
	}

	@Override
	public String toString() {
		return query.toString() + (resultType != null ? " : " + resultType.getSimpleName() : "");
	}
}
