/*
 * Copyright (C) 2008 Google Inc.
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

package com.google.inject.spi;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Binder;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.internal.Errors;
import com.google.inject.internal.GuiceInternal;
import com.google.inject.internal.MoreTypes;
import com.google.inject.util.Types;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * A lookup of the provider for a type. Lookups are created explicitly in a module using {@link
 * com.google.inject.Binder#getProvider(Class) getProvider()} statements:
 *
 * <pre>
 *     Provider&lt;PaymentService&gt; paymentServiceProvider
 *         = getProvider(PaymentService.class);</pre>
 *
 * @author jessewilson@google.com (Jesse Wilson)
 * @since 2.0
 */
public final class ProviderLookup<T> implements Element {
  /** Precomputed {@code Objects.hash(null, -1, 0)} matching {@link Dependency#hashCode()}. */
  private static final int FREESTANDING_DEPENDENCY_HASH_PREFIX = Objects.hash(null, -1, 0);

  private final Object source;

  /**
   * Stores either a canonicalized {@link Key} (for freestanding {@link #ProviderLookup(Object,
   * Key)} lookups, avoiding permanent {@link Dependency} allocation) or an explicit {@link
   * Dependency}.
   */
  private final Object keyOrDependency;

  private Provider<T> delegate;
  @Nullable private LookupProvider<T> primaryProvider;

  public ProviderLookup(Object source, Key<T> key) {
    this.source = checkNotNull(source, "source");
    this.keyOrDependency = MoreTypes.canonicalizeKey(checkNotNull(key, "key"));
  }

  /**
   * @since 4.0
   */
  public ProviderLookup(Object source, Dependency<T> dependency) {
    this.source = checkNotNull(source, "source");
    this.keyOrDependency = checkNotNull(dependency, "dependency");
  }

  @Override
  public Object getSource() {
    return source;
  }

  @SuppressWarnings("unchecked") // keyOrDependency is either Key<T> or Dependency<T>
  public Key<T> getKey() {
    return (keyOrDependency instanceof Key)
        ? (Key<T>) keyOrDependency
        : ((Dependency<T>) keyOrDependency).getKey();
  }

  /**
   * Returns the dependency for this lookup.
   *
   * @since 4.0
   */
  @SuppressWarnings("unchecked") // keyOrDependency is either Key<T> or Dependency<T>
  public Dependency<T> getDependency() {
    return (keyOrDependency instanceof Dependency)
        ? (Dependency<T>) keyOrDependency
        : Dependency.get((Key<T>) keyOrDependency);
  }

  /**
   * Internal helper returning the stored {@link Key} or {@link Dependency} without forcing eager
   * {@link Dependency} allocation during lookup processing.
   */
  public Object getKeyOrDependency(GuiceInternal guiceInternal) {
    checkNotNull(guiceInternal);
    return keyOrDependency;
  }

  /**
   * Internal helper returning the initialized non-lookup delegate of a {@link #getProvider()}
   * instance, or {@code null} if {@code provider} is not a lookup provider or has not yet been
   * initialized.
   */
  @Nullable
  public static Provider<?> getInitializedLookupDelegate(
      GuiceInternal guiceInternal, jakarta.inject.Provider<?> provider) {
    checkNotNull(guiceInternal);
    if (provider instanceof LookupProvider) {
      Provider<?> unwrapped = unwrapDelegate(((LookupProvider<?>) provider).delegate);
      return (unwrapped instanceof LookupProvider) ? null : unwrapped;
    } else {
      return null;
    }
  }

  @Override
  public <T> T acceptVisitor(ElementVisitor<T> visitor) {
    return visitor.visit(this);
  }

  /**
   * Sets the actual provider.
   *
   * @throws IllegalStateException if the delegate is already set
   */
  public void initializeDelegate(Provider<T> delegate) {
    checkState(this.delegate == null, "delegate already initialized");
    this.delegate = checkNotNull(delegate, "delegate");
    LookupProvider<T> primary = this.primaryProvider;
    if (primary != null) {
      primary.delegate = unwrapDelegate(delegate);
    }
  }

  @Override
  @SuppressWarnings("unchecked") // keyOrDependency is either Key<T> or Dependency<T>
  public void applyTo(Binder binder) {
    if (keyOrDependency instanceof Key) {
      initializeDelegate(binder.withSource(getSource()).getProvider((Key<T>) keyOrDependency));
    } else {
      initializeDelegate(
          binder.withSource(getSource()).getProvider((Dependency<T>) keyOrDependency));
    }
  }

  /**
   * Returns the delegate provider, or {@code null} if it has not yet been initialized. The delegate
   * will be initialized when this element is processed, or otherwise used to create an injector.
   */
  public Provider<T> getDelegate() {
    return delegate;
  }

  /**
   * Returns the looked up provider. The result is not valid until this lookup has been initialized,
   * which usually happens when the injector is created. The provider will throw an {@code
   * IllegalStateException} if you try to use it beforehand.
   */
  public Provider<T> getProvider() {
    LookupProvider<T> primary = this.primaryProvider;
    if (primary == null) {
      primary = new LookupProvider<>(getKey(), unwrapDelegate(delegate));
      this.primaryProvider = primary;
    }
    return primary;
  }

  @Nullable
  private static <T> Provider<T> unwrapDelegate(@Nullable Provider<T> delegate) {
    Provider<T> current = delegate;
    for (int depth = 0; depth < 32 && current instanceof LookupProvider; depth++) {
      Provider<T> next = ((LookupProvider<T>) current).delegate;
      if (next == null) {
        break;
      }
      current = next;
    }
    return current;
  }

  /**
   * Static provider wrapper so callers holding {@link #getProvider()} do not retain the enclosing
   * {@link ProviderLookup} and its {@link #source} past injector creation.
   */
  private static final class LookupProvider<T> implements ProviderWithDependencies<T> {
    private final Key<T> key;
    @Nullable volatile Provider<T> delegate;

    LookupProvider(Key<T> key, @Nullable Provider<T> delegate) {
      this.key = key;
      this.delegate = delegate;
    }

    @Override
    public T get() {
      Provider<T> local = this.delegate;
      if (local == null) {
        throw new IllegalStateException(
            "This Provider cannot be used until the Injector has been created.");
      }
      return local.get();
    }

    @Override
    public ImmutableSet<Dependency<?>> getDependencies() {
      // We depend on Provider<T>, not T directly.  This is an important distinction
      // for dependency analysis tools that short-circuit on providers.
      Key<?> providerKey = key.ofType(Types.providerOf(key.getTypeLiteral().getType()));
      return ImmutableSet.<Dependency<?>>of(Dependency.get(providerKey));
    }

    @Override
    public String toString() {
      return "Provider<" + key.getTypeLiteral() + ">";
    }
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(ProviderLookup.class)
        .add("dependency", keyOrDependency)
        .add("source", Errors.convert(source))
        .toString();
  }

  @Override
  public boolean equals(Object obj) {
    if (!(obj instanceof ProviderLookup)) {
      return false;
    }
    ProviderLookup<?> other = (ProviderLookup<?>) obj;
    return other.source.equals(source) && sameDependency(keyOrDependency, other.keyOrDependency);
  }

  private static boolean sameDependency(Object a, Object b) {
    if (a instanceof Key && b instanceof Key) {
      return a.equals(b);
    } else if (a instanceof Dependency && b instanceof Dependency) {
      return a.equals(b);
    } else if (a instanceof Key) {
      Dependency<?> d = (Dependency<?>) b;
      return d.getInjectionPoint() == null && d.getParameterIndex() == -1 && a.equals(d.getKey());
    } else {
      Dependency<?> d = (Dependency<?>) a;
      return d.getInjectionPoint() == null && d.getParameterIndex() == -1 && b.equals(d.getKey());
    }
  }

  @Override
  public int hashCode() {
    int depHash =
        (keyOrDependency instanceof Dependency)
            ? keyOrDependency.hashCode()
            : FREESTANDING_DEPENDENCY_HASH_PREFIX + keyOrDependency.hashCode();
    // Matches Objects.hashCode(dependency, source) without varargs array allocation.
    return (31 + depHash) * 31 + source.hashCode();
  }
}
