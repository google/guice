/*
 * Copyright (C) 2011 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.inject.internal;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Sets;
import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Stage;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.ProvisionListenerBinding;
import java.lang.reflect.Type;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import javax.annotation.Nullable;

/**
 * Resolves {@link ProvisionListenerStackCallback} instances for bindings.
 *
 * <p>Callbacks are created on demand rather than cached in this store because each binding queries
 * the store once during initialization and retains its own callback. Avoiding a per-binding cache
 * eliminates cache overhead and prevents retaining pre-processed {@link Binding} instances.
 *
 * <p>Thread-safe: all state is initialized in the constructor and stored in {@code final} fields,
 * and pre-deduplicated listener arrays are never mutated after construction (safe publication per
 * JLS §17.5).
 *
 * @author sameb@google.com (Sam Berlin)
 */
final class ProvisionListenerCallbackStore {

  private static final ProvisionListener[][] EMPTY_LISTENER_ARRAYS = new ProvisionListener[0][];
  private static final ProvisionListener[] EMPTY_LISTENERS = new ProvisionListener[0];

  private final ImmutableList<ProvisionListenerBinding> listenerBindings;

  /**
   * Pre-deduplicated listener arrays aligned by index with {@link #listenerBindings}.
   *
   * <p>Each non-empty entry is never mutated after construction and is shared directly across
   * {@link ProvisionListenerStackCallback} instances whenever only a single {@link
   * ProvisionListenerBinding} matches a binding.
   */
  private final ProvisionListener[][] deduplicatedListeners;

  /** Constructs a store from the injector's registered {@link ProvisionListenerBinding}s. */
  ProvisionListenerCallbackStore(List<ProvisionListenerBinding> listenerBindings) {
    if (listenerBindings.isEmpty()) {
      this.listenerBindings = ImmutableList.of();
      this.deduplicatedListeners = EMPTY_LISTENER_ARRAYS;
    } else {
      this.listenerBindings = ImmutableList.copyOf(listenerBindings);
      this.deduplicatedListeners = new ProvisionListener[this.listenerBindings.size()][];
      for (int i = 0; i < this.listenerBindings.size(); i++) {
        List<ProvisionListener> listeners = this.listenerBindings.get(i).getListeners();
        if (listeners.isEmpty()) {
          this.deduplicatedListeners[i] = EMPTY_LISTENERS;
        } else if (listeners.size() == 1) {
          this.deduplicatedListeners[i] = new ProvisionListener[] {listeners.get(0)};
        } else {
          Set<ProvisionListener> deduplicated = Sets.newLinkedHashSet(listeners);
          this.deduplicatedListeners[i] = deduplicated.toArray(EMPTY_LISTENERS);
        }
      }
    }
  }

  /**
   * Returns a {@link ProvisionListenerStackCallback} for {@code binding}, or {@code null} if no
   * listeners apply (including for internal Guice framework bindings).
   */
  @Nullable
  public <T> ProvisionListenerStackCallback<T> get(Binding<T> binding) {
    if (listenerBindings.isEmpty()) {
      return null;
    }
    // Never notify any listeners for internal bindings (Injector, Stage, Logger). Checking the
    // exact Type directly avoids static Key initialization and ImmutableSet lookup overhead.
    Key<T> key = binding.getKey();
    if (key.getAnnotationType() == null) {
      Type type = key.getTypeLiteral().getType();
      if (type == Injector.class || type == Stage.class || type == Logger.class) {
        return null;
      }
    }
    ProvisionListener[] matched = null;
    Set<ProvisionListener> merged = null;
    for (int i = 0, size = listenerBindings.size(); i < size; i++) {
      ProvisionListenerBinding provisionBinding = listenerBindings.get(i);
      if (provisionBinding.getBindingMatcher().matches(binding)) {
        ProvisionListener[] bindingListeners = deduplicatedListeners[i];
        if (bindingListeners.length > 0) {
          if (matched == null) {
            matched = bindingListeners;
          } else {
            if (merged == null) {
              merged =
                  Sets.newLinkedHashSetWithExpectedSize(matched.length + bindingListeners.length);
              Collections.addAll(merged, matched);
            }
            Collections.addAll(merged, bindingListeners);
          }
        }
      }
    }
    if (matched == null) {
      return null;
    } else if (merged == null) {
      return ProvisionListenerStackCallback.fromDeduplicated(binding, matched);
    } else {
      return ProvisionListenerStackCallback.fromDeduplicated(
          binding, merged.toArray(EMPTY_LISTENERS));
    }
  }

  /**
   * No-op retained for callers cleaning up failed JIT bindings: callbacks are not cached in this
   * store because each binding caches its own callback upon initialization.
   */
  boolean remove(Binding<?> type) {
    return false;
  }
}
