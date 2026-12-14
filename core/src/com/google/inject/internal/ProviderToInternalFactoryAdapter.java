/*
 * Copyright (C) 2006 Google Inc.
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

import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.spi.Dependency;
import javax.annotation.Nullable;

/**
 * A provider that wraps an internal factory in order to pass to Scope instances.
 *
 * <p>This differs from the {@code Provider} instances constructed by the {@link InjectorImpl} in 2
 * ways:
 *
 * <ul>
 *   <li>It always pretends that the binding is linked, to support scoping implicit bindings.
 *   <li>It throws a slightly different ProvisionException if an error occurs. It doesn't add the
 *       current Dependency to the provision source stack.
 * </ul>
 *
 * @author crazybob@google.com (Bob Lee)
 */
public class ProviderToInternalFactoryAdapter<T> implements Provider<T> {

  private final InjectorImpl injector;
  final InternalFactory<? extends T> internalFactory;

  static <T> ProviderToInternalFactoryAdapter<T> create(
      InjectorImpl injector, InternalFactory<? extends T> internalFactory) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return InternalMethodHandles.makeScopedProvider(internalFactory, injector);
    }

    return new ProviderToInternalFactoryAdapter<>(injector, internalFactory);
  }

  /**
   * Creates an unscoped adapter for a non-singleton custom scope. When method handles are disabled,
   * returns a {@link KeyedProviderToInternalFactoryAdapter} so direct zero-context scope providers
   * can resolve a fallback {@link Dependency} lazily on cache misses.
   */
  static <T> ProviderToInternalFactoryAdapter<T> createForCustomScope(
      InjectorImpl injector, InternalFactory<? extends T> internalFactory, Key<T> key) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return InternalMethodHandles.makeScopedProvider(internalFactory, injector);
    }

    return new KeyedProviderToInternalFactoryAdapter<>(injector, internalFactory, key);
  }

  protected ProviderToInternalFactoryAdapter(
      InjectorImpl injector, InternalFactory<? extends T> internalFactory) {
    this.injector = injector;
    this.internalFactory = internalFactory;
  }

  /**
   * Resolves the {@link Dependency} for this unscoped creation given the previous context
   * dependency and its owning adapter.
   */
  Dependency<?> resolveDependency(Dependency<?> prevDep, @Nullable Object prevOwner) {
    return prevDep;
  }

  @Override
  public T get() {
    InternalContext context = injector.enterContext();
    Dependency<?> prevDep = context.getDependency();
    Object prevOwner = context.getDependencyOwner();
    Dependency<?> dep = resolveDependency(prevDep, prevOwner);
    // Clear the outer dependency while executing the unscoped factory so nested custom-scope
    // direct providers never mistake an enclosing scope's dependency for their own.
    if (prevDep != null || prevOwner != null) {
      context.setDependency(null, null);
    }
    try {
      return doGet(context, dep);
    } catch (InternalProvisionException e) {
      throw e.toProvisionException();
    } finally {
      if (prevDep != null || prevOwner != null) {
        context.setDependency(prevDep, prevOwner);
      }
      context.close();
    }
  }

  /**
   * Non-singleton custom-scope adapter that remembers its bound {@link Key} (lazily materialized
   * into {@link Dependency#get}) so direct zero-context scope providers can enter {@link
   * InternalContext} lazily on cache misses without leaking stale outer dependencies across nested
   * scopes.
   */
  static final class KeyedProviderToInternalFactoryAdapter<T>
      extends ProviderToInternalFactoryAdapter<T> {
    // Stores Key<T> initially and lazily promotes to Dependency<T> on the first fallback miss.
    // Using a single field keeps object size at 24 B under standard compressed OOPs. Benign races
    // publish an equal immutable Dependency whose fields are final (JLS 17.5 safe publication).
    @LazyInit private Object keyOrDependency;

    KeyedProviderToInternalFactoryAdapter(
        InjectorImpl injector, InternalFactory<? extends T> internalFactory, Key<T> key) {
      super(injector, internalFactory);
      this.keyOrDependency = key;
    }

    Key<?> getKey() {
      Object kod = this.keyOrDependency;
      return kod instanceof Dependency ? ((Dependency<?>) kod).getKey() : (Key<?>) kod;
    }

    @Override
    Dependency<?> resolveDependency(Dependency<?> prevDep, @Nullable Object prevOwner) {
      if (prevOwner == this && prevDep != null) {
        return prevDep;
      }
      Object kod = this.keyOrDependency;
      if (kod instanceof Dependency) {
        return (Dependency<?>) kod;
      } else {
        Dependency<?> dep = Dependency.get((Key<?>) kod);
        this.keyOrDependency = dep;
        return dep;
      }
    }
  }

  // Exposed so it can be overridden by the generated provider when method handles are enabled.
  // See InternalMethodHandles.makeScopedProvider.
  protected T doGet(InternalContext context, Dependency<?> dependency)
      throws InternalProvisionException {
    // Always pretend that we are a linked binding, to support
    // scoping implicit bindings.  If we are not actually a linked
    // binding, we'll fail properly elsewhere in the chain.
    return internalFactory.get(context, dependency, true);
  }

  /** Exposed for SingletonScope. */
  InjectorImpl getInjector() {
    return injector;
  }

  @Override
  public String toString() {
    return internalFactory.toString();
  }
}
