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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.inject.spi.Dependency;
import com.google.inject.spi.ProviderInstanceBinding;
import java.lang.invoke.MethodHandle;

/**
 * Adapts {@link ProviderInstanceBinding} providers, ensuring circular proxies fail (or proxy)
 * properly.
 *
 * @author sameb@google.com (Sam Berlin)
 */
final class InternalFactoryToInitializableAdapter<T> extends ProviderInternalFactory<T> {

  private final ProvisionListenerStackCallback<T> provisionCallback;
  // Holds Initializable<Provider<? extends T>> until READY, then promotes directly to the ready
  // Provider so InjectableReference can be garbage collected. Initializable is package-private, so
  // a ready Provider can never implement Initializable.
  private volatile Object readyOrInitializable;

  public InternalFactoryToInitializableAdapter(
      Class<? super T> rawType,
      Initializable<? extends jakarta.inject.Provider<? extends T>> initializable,
      Object source,
      ProvisionListenerStackCallback<T> provisionCallback,
      int circularFactoryId) {
    super(rawType, source, circularFactoryId);
    this.provisionCallback = provisionCallback;
    this.readyOrInitializable = checkNotNull(initializable, "provider");
  }

  @Override
  public T get(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException {
    Object x = readyOrInitializable;
    jakarta.inject.Provider<? extends T> provider;
    if (x instanceof Initializable) {
      @SuppressWarnings(
          "unchecked") // only Initializable<Provider<? extends T>> or Provider is stored
      Initializable<? extends jakarta.inject.Provider<? extends T>> init =
          (Initializable<? extends jakarta.inject.Provider<? extends T>>) x;
      provider = init.get(context);
      jakarta.inject.Provider<? extends T> ready = init.getIfReady();
      if (ready != null) {
        readyOrInitializable = ready;
      }
    } else {
      @SuppressWarnings(
          "unchecked") // only Initializable<Provider<? extends T>> or Provider is stored
      jakarta.inject.Provider<? extends T> readyProvider = (jakarta.inject.Provider<? extends T>) x;
      provider = readyProvider;
    }
    return circularGet(provider, context, dependency, provisionCallback);
  }

  @Override
  MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
    Object x = readyOrInitializable;
    MethodHandle providerHandle;
    if (x instanceof Initializable) {
      @SuppressWarnings(
          "unchecked") // only Initializable<Provider<? extends T>> or Provider is stored
      Initializable<? extends jakarta.inject.Provider<? extends T>> init =
          (Initializable<? extends jakarta.inject.Provider<? extends T>>) x;
      jakarta.inject.Provider<? extends T> ready = init.getIfReady();
      if (ready != null) {
        readyOrInitializable = ready;
        providerHandle = InternalMethodHandles.constantFactoryGetHandle(ready);
      } else {
        providerHandle = InternalMethodHandles.initializableFactoryGetHandle(init);
      }
    } else {
      providerHandle = InternalMethodHandles.constantFactoryGetHandle(x);
    }
    return makeCachable(circularGetHandle(providerHandle, provisionCallback));
  }

  @Override
  public String toString() {
    return readyOrInitializable.toString();
  }
}
