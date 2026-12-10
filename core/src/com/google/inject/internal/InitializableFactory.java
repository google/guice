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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.MoreObjects;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.spi.Dependency;
import javax.annotation.Nullable;

/**
 * @author crazybob@google.com (Bob Lee)
 */
final class InitializableFactory<T> extends InternalFactory<T> {

  // Holds Initializable<T> until it becomes READY, then promotes directly to T so
  // InjectableReference and its metadata can be garbage collected. Initializable is
  // package-private, so a user-bound instance T can never implement Initializable.
  private volatile Object readyOrInitializable;

  public InitializableFactory(Initializable<T> initializable) {
    this.readyOrInitializable = checkNotNull(initializable, "initializable");
  }

  /**
   * Returns the initialized instance if already promoted or if the underlying {@link Initializable}
   * is now {@code READY} (promoting {@link #readyOrInitializable}), or {@code null} otherwise.
   */
  @Nullable
  private T peekReady() {
    Object x = readyOrInitializable;
    if (!(x instanceof Initializable)) {
      @SuppressWarnings("unchecked") // only Initializable<T> or T is stored
      T value = (T) x;
      return value;
    } else {
      @SuppressWarnings("unchecked") // only Initializable<T> or T is stored
      Initializable<T> init = (Initializable<T>) x;
      T ready = init.getIfReady();
      if (ready != null) {
        readyOrInitializable = ready;
      }
      return ready;
    }
  }

  @Override
  public T get(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException {
    // NOTE: we do not need to check nullishness here because Initializables never contain nulls.
    Object x = readyOrInitializable;
    if (!(x instanceof Initializable)) {
      @SuppressWarnings("unchecked") // only Initializable<T> or T is stored
      T value = (T) x;
      return value;
    } else {
      @SuppressWarnings("unchecked") // only Initializable<T> or T is stored
      Initializable<T> init = (Initializable<T>) x;
      T value = init.get(context);
      T ready = init.getIfReady();
      if (ready != null) {
        readyOrInitializable = ready;
      }
      return value;
    }
  }

  @Override
  MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
    Object x = readyOrInitializable;
    if (x instanceof Initializable) {
      @SuppressWarnings("unchecked") // only Initializable<T> or T is stored
      Initializable<T> init = (Initializable<T>) x;
      T ready = init.getIfReady();
      if (ready != null) {
        readyOrInitializable = ready;
        x = ready;
      } else {
        return makeCachable(InternalMethodHandles.initializableFactoryGetHandle(init));
      }
    }
    return makeCachable(InternalMethodHandles.constantFactoryGetHandle(x));
  }

  @Override
  Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
    return makeProviderInternal(injector, key);
  }

  @Override
  public Provider<T> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
    return makeProviderInternal(injector, dependency);
  }

  private Provider<T> makeProviderInternal(InjectorImpl injector, Object keyOrDependency) {
    T ready = peekReady();
    if (ready != null) {
      return InternalFactory.makeProviderFor(ready, this);
    } else {
      return new Provider<T>() {
        @Override
        public T get() {
          // Avoid calling `enterContext` when already ready (including before first Provider.get).
          T readyVal = peekReady();
          if (readyVal != null) {
            return readyVal;
          } else {
            try (InternalContext context = injector.enterContext()) {
              return InitializableFactory.this.get(context, null, /* linked= */ false);
            } catch (InternalProvisionException e) {
              throw e.addSource(InternalFactory.toDependency(keyOrDependency))
                  .toProvisionException();
            }
          }
        }

        @Override
        public String toString() {
          return InitializableFactory.this.toString();
        }
      };
    }
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(InitializableFactory.class)
        .add("value", readyOrInitializable)
        .toString();
  }
}
