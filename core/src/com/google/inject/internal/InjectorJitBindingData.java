package com.google.inject.internal;

import static com.google.common.base.Preconditions.checkState;

import com.google.common.collect.Maps;
import com.google.inject.Key;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/**
 * A container for most just-in-time (JIT) binding data corresponding to an Injector. It
 * includes @Inject constructor bindings. It does not include {@link MembersInjectorStore} or {@link
 * ProvisionListenerCallbackStore}, which are still stored in {@link InjectorImpl}.
 *
 * <p>Completed JIT bindings are published into {@link #publishedJitBindings} for lock-free lookups.
 * While a top-level JIT creation is in progress under {@link #lock()}, newly created bindings are
 * staged in {@link #stagedJitBindings} so concurrent lock-free readers never observe partially
 * initialized or about-to-be-rolled-back bindings.
 */
final class InjectorJitBindingData {
  /**
   * Published just-in-time binding cache. Safe for lock-free reads. All writes are guarded by
   * {@link #lock()}, and newly created JIT bindings are published only after top-level JIT creation
   * finishes initialization and any failure rollback. Reading a binding from this {@link
   * ConcurrentHashMap} establishes a happens-before edge from all initialization writes performed
   * prior to publication.
   */
  @Nullable private volatile ConcurrentHashMap<Key<?>, BindingImpl<?>> publishedJitBindings;

  /**
   * In-flight just-in-time bindings staged during an active top-level JIT creation on the thread
   * holding {@link #lock()}. Lazily allocated on the first staged binding and cleared to {@code
   * null} when top-level JIT creation completes. Guarded by {@link #lock()}.
   */
  @Nullable private Map<Key<?>, BindingImpl<?>> stagedJitBindings;

  /**
   * Cache of Keys that we were unable to create JIT bindings for, so we don't keep trying. Lazily
   * allocated; guarded by {@link #lock()}.
   */
  @Nullable private Set<Key<?>> failedJitBindings;

  // The set of JIT binding keys that are banned for this particular injector, because a binding
  // already exists in a child injector. Guarded by {@link #lock()}.
  private final WeakKeySet bannedKeys;

  // The InjectorJitBindingData corresponding to the Injector's parent, if it exists.
  @Nullable private final InjectorJitBindingData parent;

  /**
   * The highest ancestor {@link InjectorJitBindingData}, used both as the monitor lock for
   * thread-safe writes and to coordinate nested JIT creation staging across the entire injector
   * hierarchy.
   */
  private final InjectorJitBindingData root;

  /**
   * Active JIT creation nesting depth across the hierarchy. Used only on {@link #root}; guarded by
   * {@link #lock()}.
   */
  private int jitCreationDepth;

  /**
   * {@link InjectorJitBindingData} instances in this hierarchy that have non-null {@link
   * #stagedJitBindings} during the active top-level JIT creation. Used only on {@link #root};
   * guarded by {@link #lock()}.
   */
  @Nullable private List<InjectorJitBindingData> dirtyStaged;

  InjectorJitBindingData(Optional<InjectorJitBindingData> parent) {
    this.parent = parent.orElse(null);
    this.root = this.parent != null ? this.parent.root : this;
    this.bannedKeys = new WeakKeySet(this.root);
  }

  /**
   * Returns an unmodifiable map containing all JIT bindings in this injector (both published and
   * any currently staged bindings). Must be called while holding {@link #lock()}.
   */
  Map<Key<?>, BindingImpl<?>> getJitBindings() {
    ConcurrentHashMap<Key<?>, BindingImpl<?>> published = publishedJitBindings;
    Map<Key<?>, BindingImpl<?>> staged = stagedJitBindings;
    if (staged == null || staged.isEmpty()) {
      return published == null ? Collections.emptyMap() : Collections.unmodifiableMap(published);
    }
    int size = (published == null ? 0 : published.size()) + staged.size();
    Map<Key<?>, BindingImpl<?>> combined = Maps.newHashMapWithExpectedSize(size);
    if (published != null) {
      combined.putAll(published);
    }
    combined.putAll(staged);
    return Collections.unmodifiableMap(combined);
  }

  /**
   * Performs a lock-free lookup of a fully initialized, published JIT binding for {@code key}, or
   * returns {@code null} if none has been published yet.
   */
  @Nullable
  <T> BindingImpl<T> getPublishedJitBinding(Key<T> key) {
    ConcurrentHashMap<Key<?>, BindingImpl<?>> published = publishedJitBindings;
    if (published == null) {
      return null;
    }
    @SuppressWarnings("unchecked") // safe because putJitBinding maintains this relationship
    BindingImpl<T> binding = (BindingImpl<T>) published.get(key);
    return binding;
  }

  /**
   * Looks up a JIT binding for {@code key}, checking staged in-flight bindings before published
   * bindings so circular dependencies resolve during creation. Must be called while holding {@link
   * #lock()}.
   */
  @Nullable
  <T> BindingImpl<T> getJitBinding(Key<T> key) {
    Map<Key<?>, BindingImpl<?>> staged = stagedJitBindings;
    if (staged != null) {
      @SuppressWarnings("unchecked") // safe because putJitBinding maintains this relationship
      BindingImpl<T> binding = (BindingImpl<T>) staged.get(key);
      if (binding != null) {
        return binding;
      }
    }
    return getPublishedJitBinding(key);
  }

  /**
   * Marks the start of a (possibly recursive) JIT binding creation scope. Bindings added via {@link
   * #putJitBinding} while the depth is positive remain staged until the outermost matching {@link
   * #endJitCreation()} call completes. Must be called while holding {@link #lock()}.
   */
  void beginJitCreation() {
    root.jitCreationDepth++;
  }

  /**
   * Marks the end of a JIT binding creation scope. When the outermost scope exits, flushes all
   * remaining staged bindings across the hierarchy into {@link #publishedJitBindings}. Must be
   * called while holding {@link #lock()}.
   */
  void endJitCreation() {
    checkState(
        root.jitCreationDepth > 0, "endJitCreation() called without matching beginJitCreation()");
    if (--root.jitCreationDepth == 0) {
      List<InjectorJitBindingData> dirty = root.dirtyStaged;
      if (dirty != null) {
        root.dirtyStaged = null;
        try {
          for (InjectorJitBindingData data : dirty) {
            data.flushStagedToPublished();
          }
        } finally {
          for (InjectorJitBindingData data : dirty) {
            data.stagedJitBindings = null;
          }
        }
      }
    }
  }

  private void recordDirtyStaged(InjectorJitBindingData data) {
    // Called at most once per InjectorJitBindingData per top-level JIT creation (only when its
    // stagedJitBindings transitions from null to non-null), so entries are inherently unique.
    if (dirtyStaged == null) {
      dirtyStaged = new ArrayList<>();
    }
    dirtyStaged.add(data);
  }

  private void flushStagedToPublished() {
    Map<Key<?>, BindingImpl<?>> staged = stagedJitBindings;
    stagedJitBindings = null;
    if (staged != null && !staged.isEmpty()) {
      getOrCreatePublishedJitBindings().putAll(staged);
    }
  }

  private ConcurrentHashMap<Key<?>, BindingImpl<?>> getOrCreatePublishedJitBindings() {
    ConcurrentHashMap<Key<?>, BindingImpl<?>> published = publishedJitBindings;
    if (published == null) {
      published = new ConcurrentHashMap<>();
      publishedJitBindings = published;
    }
    return published;
  }

  /**
   * Stores a JIT binding for {@code key}, staging it while {@link #root}'s JIT creation depth is
   * positive and publishing it immediately otherwise. Must be called while holding {@link #lock()}.
   */
  <T> void putJitBinding(Key<T> key, BindingImpl<T> binding) {
    if (root.jitCreationDepth > 0) {
      Map<Key<?>, BindingImpl<?>> staged = stagedJitBindings;
      if (staged == null) {
        staged = new HashMap<>();
        stagedJitBindings = staged;
        root.recordDirtyStaged(this);
      }
      staged.put(key, binding);
    } else {
      getOrCreatePublishedJitBindings().put(key, binding);
    }
  }

  /**
   * Removes any staged or published JIT binding for {@code key}. Must be called while holding
   * {@link #lock()}.
   */
  void removeJitBinding(Key<?> key) {
    Map<Key<?>, BindingImpl<?>> staged = stagedJitBindings;
    if (staged != null) {
      staged.remove(key);
    }
    ConcurrentHashMap<Key<?>, BindingImpl<?>> published = publishedJitBindings;
    if (published != null) {
      published.remove(key);
    }
  }

  /**
   * Returns {@code true} if creating a JIT binding for {@code key} has previously failed. Must be
   * called while holding {@link #lock()}.
   */
  boolean isFailedJitBinding(Key<?> key) {
    return failedJitBindings != null && failedJitBindings.contains(key);
  }

  /**
   * Records that JIT binding creation failed for {@code key}. Must be called holding {@link
   * #lock()}.
   */
  void addFailedJitBinding(Key<?> key) {
    if (failedJitBindings == null) {
      failedJitBindings = new HashSet<>();
    }
    failedJitBindings.add(key);
  }

  /**
   * Forbids the corresponding injector and its ancestors from creating a binding to {@code key}.
   * Child injectors ban their bound keys on their parent injectors to prevent just-in-time bindings
   * on the parent injector that would conflict, and pass along their InjectorBindingData to control
   * the banned key's lifetime.
   */
  void banKey(Key<?> key, InjectorBindingData injectorBindingData, Object source) {
    banKeyInParent(key, injectorBindingData, source);
    bannedKeys.add(key, injectorBindingData, source);
  }

  /**
   * Similar to {@link #banKey(Key, InjectorBindingData, Object)} but we only begin banning the
   * binding at the parent level. This is used to prevent JIT bindings in the parent injector from
   * overriding explicit bindings declared in a child injector.
   */
  void banKeyInParent(Key<?> key, InjectorBindingData injectorBindingData, Object source) {
    if (parent != null) {
      parent.banKey(key, injectorBindingData, source);
    }
  }

  /**
   * Returns {@code true} if {@code key} is forbidden from being bound in the injector corresponding
   * to this data object, indicating a child has bound it. Must be called while holding {@link
   * #lock()}.
   */
  boolean isBannedKey(Key<?> key) {
    return bannedKeys.contains(key);
  }

  /** Returns the sources of a banned key. Must be called while holding {@link #lock()}. */
  Set<Object> getSourcesForBannedKey(Key<?> key) {
    return bannedKeys.getSources(key);
  }

  /** Returns the hierarchy monitor lock guarding writes and staging state. */
  Object lock() {
    return root;
  }
}
