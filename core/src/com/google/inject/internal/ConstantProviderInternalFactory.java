/*
 * Copyright (C) 2025 Google Inc.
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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.inject.Key;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.ProviderLookup;
import javax.annotation.Nullable;
import jakarta.inject.Provider;

/** An InternalFactory that delegates to a constant provider. */
final class ConstantProviderInternalFactory<T> extends ProviderInternalFactory<T> {
  private final Provider<T> provider;
  @Nullable private final ProvisionListenerStackCallback<T> provisionCallback;

  ConstantProviderInternalFactory(
      Class<? super T> rawType,
      Provider<T> provider,
      Object source,
      @Nullable ProvisionListenerStackCallback<T> provisionCallback,
      int circularFactoryId) {
    super(rawType, source, circularFactoryId);
    this.provider = checkNotNull(provider);
    this.provisionCallback = provisionCallback;
  }

  @Override
  public T get(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException {
    return circularGet(provider, context, dependency, provisionCallback);
  }

  /**
   * Unwraps an initialized {@link ProviderLookup} delegate when method handles are disabled, no
   * provision listeners are registered, and the delegate already holds a non-null constant or
   * cached singleton value assignable to {@link #providedRawType}.
   */
  @Nullable
  private T peekUnwrappedLookupConstant() {
    if (provisionCallback != null || InternalFlags.getUseMethodHandlesOption()) {
      return null;
    }
    com.google.inject.Provider<?> unwrapped =
        ProviderLookup.getInitializedLookupDelegate(GuiceInternal.GUICE_INTERNAL, provider);
    Object val;
    if (unwrapped instanceof InstanceProvider) {
      val = unwrapped.get();
    } else if (unwrapped instanceof InternalFactory.CachedSingletonProvider) {
      val = ((InternalFactory.CachedSingletonProvider) unwrapped).peekCachedNonNullValue();
    } else {
      return null;
    }
    if (val != null && providedRawType.isInstance(val)) {
      @SuppressWarnings("unchecked") // validated via providedRawType.isInstance(val)
      T typed = (T) val;
      return typed;
    } else {
      return null;
    }
  }

  @Override
  boolean isInvariant(int remainingHops) {
    return peekUnwrappedLookupConstant() != null;
  }

  @Nullable
  @Override
  T peekCachedInvariantValue() {
    return peekUnwrappedLookupConstant();
  }

  @Override
  com.google.inject.Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
    T val = peekUnwrappedLookupConstant();
    if (val != null) {
      return InternalFactory.makeProviderFor(val, this);
    } else {
      return super.makeProviderForKey(injector, key);
    }
  }

  @Override
  public com.google.inject.Provider<T> makeProvider(
      InjectorImpl injector, Dependency<?> dependency) {
    T val = peekUnwrappedLookupConstant();
    if (val != null) {
      return InternalFactory.makeProviderFor(val, this);
    } else {
      return super.makeProvider(injector, dependency);
    }
  }

  @Override
  MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
    return makeCachable(
        circularGetHandleImmediate(
            InternalMethodHandles.constantFactoryGetHandle(provider), provisionCallback));
  }
}
