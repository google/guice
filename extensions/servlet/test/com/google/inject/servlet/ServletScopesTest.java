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

package com.google.inject.servlet;

import static com.google.common.base.Preconditions.checkState;
import static com.google.inject.name.Names.named;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.BindingAnnotation;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.OutOfScopeException;
import com.google.inject.PrivateModule;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.ScopeAnnotation;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.PrivateElements;
import com.google.inject.util.Providers;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import junit.framework.TestCase;

/**
 * Tests for {@link ServletScopes}.
 *
 * @author forster@google.com (Mike Forster)
 */
public class ServletScopesTest extends TestCase {
  public void testIsRequestScopedPositive() {
    final Key<String> a = Key.get(String.class, named("A"));
    final Key<String> b = Key.get(String.class, named("B"));
    final Key<String> c = Key.get(String.class, named("C"));
    final Key<String> d = Key.get(String.class, named("D"));
    final Key<Object> e = Key.get(Object.class, named("E"));
    final Key<String> f = Key.get(String.class, named("F"));
    final Key<String> g = Key.get(String.class, named("G"));

    Module requestScopedBindings =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(a).to(b);
            bind(b).to(c);
            bind(c).toProvider(Providers.of("c")).in(ServletScopes.REQUEST);
            bind(d).toProvider(Providers.of("d")).in(RequestScoped.class);
            bind(e).to(AnnotatedRequestScopedClass.class);
            install(
                new PrivateModule() {
                  @Override
                  protected void configure() {
                    bind(f).toProvider(Providers.of("f")).in(RequestScoped.class);
                    expose(f);
                  }
                });
          }

          @Provides
          @Named("G")
          @RequestScoped
          String provideG() {
            return "g";
          }
        };

    @SuppressWarnings("unchecked") // we know the module contains only bindings
    List<Element> moduleBindings = Elements.getElements(requestScopedBindings);
    ImmutableMap<Key<?>, Binding<?>> map = indexBindings(moduleBindings);
    // linked bindings are not followed by modules
    assertFalse(ServletScopes.isRequestScoped(map.get(a)));
    assertFalse(ServletScopes.isRequestScoped(map.get(b)));
    assertTrue(ServletScopes.isRequestScoped(map.get(c)));
    assertTrue(ServletScopes.isRequestScoped(map.get(d)));
    // annotated classes are not followed by modules
    assertFalse(ServletScopes.isRequestScoped(map.get(e)));
    assertTrue(ServletScopes.isRequestScoped(map.get(f)));
    assertTrue(ServletScopes.isRequestScoped(map.get(g)));

    Injector injector = Guice.createInjector(requestScopedBindings, new ServletModule());
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(a)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(b)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(c)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(d)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(e)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(f)));
    assertTrue(ServletScopes.isRequestScoped(injector.getBinding(g)));
  }

  public void testIsRequestScopedNegative() {
    final Key<String> a = Key.get(String.class, named("A"));
    final Key<String> b = Key.get(String.class, named("B"));
    final Key<String> c = Key.get(String.class, named("C"));
    final Key<String> d = Key.get(String.class, named("D"));
    final Key<String> e = Key.get(String.class, named("E"));
    final Key<String> f = Key.get(String.class, named("F"));
    final Key<String> g = Key.get(String.class, named("G"));
    final Key<String> h = Key.get(String.class, named("H"));
    final Key<String> i = Key.get(String.class, named("I"));
    final Key<String> j = Key.get(String.class, named("J"));

    Module requestScopedBindings =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(a).to(b);
            bind(b).to(c);
            bind(c).toProvider(Providers.of("c")).in(Scopes.NO_SCOPE);
            bind(d).toInstance("d");
            bind(e).toProvider(Providers.of("e")).asEagerSingleton();
            bind(f).toProvider(Providers.of("f")).in(Scopes.SINGLETON);
            bind(g).toProvider(Providers.of("g")).in(Singleton.class);
            bind(h).toProvider(Providers.of("h")).in(CustomScoped.class);
            bindScope(CustomScoped.class, Scopes.NO_SCOPE);
            install(
                new PrivateModule() {
                  @Override
                  protected void configure() {
                    bind(i).toProvider(Providers.of("i")).in(CustomScoped.class);
                    expose(i);
                  }
                });
          }

          @Provides
          @Named("J")
          @CustomScoped
          String provideJ() {
            return "j";
          }
        };

    @SuppressWarnings("unchecked") // we know the module contains only bindings
    List<Element> moduleBindings = Elements.getElements(requestScopedBindings);
    ImmutableMap<Key<?>, Binding<?>> map = indexBindings(moduleBindings);
    assertFalse(ServletScopes.isRequestScoped(map.get(a)));
    assertFalse(ServletScopes.isRequestScoped(map.get(b)));
    assertFalse(ServletScopes.isRequestScoped(map.get(c)));
    assertFalse(ServletScopes.isRequestScoped(map.get(d)));
    assertFalse(ServletScopes.isRequestScoped(map.get(e)));
    assertFalse(ServletScopes.isRequestScoped(map.get(f)));
    assertFalse(ServletScopes.isRequestScoped(map.get(g)));
    assertFalse(ServletScopes.isRequestScoped(map.get(h)));
    assertFalse(ServletScopes.isRequestScoped(map.get(i)));
    assertFalse(ServletScopes.isRequestScoped(map.get(j)));

    Injector injector = Guice.createInjector(requestScopedBindings);
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(a)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(b)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(c)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(d)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(e)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(f)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(g)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(h)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(i)));
    assertFalse(ServletScopes.isRequestScoped(injector.getBinding(j)));
  }

  @RequestScoped
  static class AnnotatedRequestScopedClass {}

  @Target({ElementType.TYPE, ElementType.METHOD})
  @Retention(RUNTIME)
  @ScopeAnnotation
  private @interface CustomScoped {}

  @Retention(RUNTIME)
  @BindingAnnotation
  private @interface CountingQualifier {
    String value();
  }

  private interface CircularA {}

  private interface CircularB {
    CircularA getA();
  }

  private static class CircularAImpl implements CircularA {
    @Inject
    CircularAImpl(CircularB b, AtomicBoolean failFirst) {
      assertTrue(Scopes.isCircularProxy(b.getA()));
      checkState(!failFirst.getAndSet(false), "transient failure after circular proxy lookup");
    }
  }

  private static class CircularBImpl implements CircularB {
    private final CircularA a;

    @Inject
    CircularBImpl(CircularA a) {
      this.a = a;
    }

    @Override
    public CircularA getA() {
      return a;
    }
  }

  private ImmutableMap<Key<?>, Binding<?>> indexBindings(Iterable<Element> elements) {
    ImmutableMap.Builder<Key<?>, Binding<?>> builder = ImmutableMap.builder();
    for (Element element : elements) {
      if (element instanceof Binding) {
        Binding<?> binding = (Binding<?>) element;
        builder.put(binding.getKey(), binding);
      } else if (element instanceof PrivateElements) {
        PrivateElements privateElements = (PrivateElements) element;
        Map<Key<?>, Binding<?>> privateBindings = indexBindings(privateElements.getElements());
        for (Key<?> exposed : privateElements.getExposedKeys()) {
          builder.put(exposed, privateBindings.get(exposed));
        }
      }
    }
    return builder.buildOrThrow();
  }

  public void testRequestScope_toString_formatsScopeAndProvider() {
    Key<String> key = Key.get(String.class, named("to-string"));
    Provider<String> creator = () -> "value";
    Provider<String> scoped = ServletScopes.REQUEST.scope(key, creator);

    assertEquals("ServletScopes.REQUEST", ServletScopes.REQUEST.toString());
    assertEquals(creator + "[ServletScopes.REQUEST]", scoped.toString());
  }

  public void testRequestScope_httpRequest_cachesValuePerRequest() {
    Key<String> key = Key.get(String.class, named("cached-attr"));
    AtomicInteger creations = new AtomicInteger();
    Provider<String> creator = () -> "value-" + creations.incrementAndGet();
    Provider<String> scoped = ServletScopes.REQUEST.scope(key, creator);

    HttpServletRequest request1 = newAttributeTrackingRequest(new HashMap<>(), new ArrayList<>());
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request1, request1, null).open()) {
      assertEquals("value-1", scoped.get());
      assertEquals("value-1", scoped.get());
    }
    assertEquals(1, creations.get());

    HttpServletRequest request2 = newAttributeTrackingRequest(new HashMap<>(), new ArrayList<>());
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request2, request2, null).open()) {
      assertEquals("value-2", scoped.get());
    }
    assertEquals(2, creations.get());
  }

  public void testRequestScope_httpRequest_reusesAttributeNameInstance() {
    Key<String> key = Key.get(String.class, named("cached-attr"));
    AtomicInteger creations = new AtomicInteger();
    Provider<String> scoped =
        ServletScopes.REQUEST.scope(key, () -> "value-" + creations.incrementAndGet());

    List<String> seenNames = new ArrayList<>();
    HttpServletRequest request1 = newAttributeTrackingRequest(new HashMap<>(), seenNames);
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request1, request1, null).open()) {
      scoped.get();
      scoped.get();
    }

    HttpServletRequest request2 = newAttributeTrackingRequest(new HashMap<>(), seenNames);
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request2, request2, null).open()) {
      scoped.get();
    }

    // Every getAttribute/setAttribute call across both requests must reuse the exact cached String
    // (request1: miss get + set + hit get; request2: miss get + set = 5 calls).
    assertEquals(5, seenNames.size());
    String expectedName = key.toString();
    String firstSeen = seenNames.get(0);
    assertEquals(expectedName, firstSeen);
    for (String seen : seenNames) {
      assertSame(firstSeen, seen);
    }
  }

  public void testRequestScope_httpRequest_cachesNullAsSentinel() {
    AtomicInteger nullCreations = new AtomicInteger();
    Provider<String> nullableScoped =
        ServletScopes.REQUEST.scope(
            Key.get(String.class, named("nullable-http")),
            () -> {
              nullCreations.incrementAndGet();
              return null;
            });
    Map<String, Object> nullAttributes = new HashMap<>();
    HttpServletRequest nullRequest = newAttributeTrackingRequest(nullAttributes, new ArrayList<>());

    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(nullRequest, nullRequest, null).open()) {
      assertNull(nullableScoped.get());
      assertNull(nullableScoped.get());
    }

    assertEquals(1, nullCreations.get());
    assertSame(
        ServletScopes.NullObject.INSTANCE,
        nullAttributes.get(Key.get(String.class, named("nullable-http")).toString()));
  }

  public void testRequestScope_httpServletRequestKey_outOfScope_throwsException() {
    assertContextKeyOutOfScopeThrows(Key.get(HttpServletRequest.class));
  }

  public void testRequestScope_httpServletResponseKey_outOfScope_throwsException() {
    assertContextKeyOutOfScopeThrows(Key.get(HttpServletResponse.class));
  }

  public void testRequestScope_requestParametersKey_outOfScope_throwsException() {
    assertContextKeyOutOfScopeThrows(new Key<Map<String, String[]>>(RequestParameters.class) {});
  }

  public void testRequestScope_httpServletRequestKey_inScope_bypassesRequestAttributes() {
    assertContextKeyBypassesRequestAttributes(Key.get(HttpServletRequest.class));
  }

  public void testRequestScope_httpServletResponseKey_inScope_bypassesRequestAttributes() {
    assertContextKeyBypassesRequestAttributes(Key.get(HttpServletResponse.class));
  }

  public void testRequestScope_requestParametersKey_inScope_bypassesRequestAttributes() {
    assertContextKeyBypassesRequestAttributes(
        new Key<Map<String, String[]>>(RequestParameters.class) {});
  }

  public void testRequestScope_nonHttpRequest_cachesValues() {
    Key<String> valueKey = Key.get(String.class, named("non-http-value"));
    AtomicInteger valueCalls = new AtomicInteger();
    Provider<String> valueScoped =
        ServletScopes.REQUEST.scope(valueKey, () -> "v-" + valueCalls.incrementAndGet());

    try (RequestScoper.CloseableScope scope =
        ServletScopes.scopeRequest(ImmutableMap.of()).open()) {
      assertEquals("v-1", valueScoped.get());
      assertEquals("v-1", valueScoped.get());
    }

    assertEquals(1, valueCalls.get());
  }

  public void testRequestScope_nonHttpRequest_cachesNulls() {
    Key<String> nullKey = Key.get(String.class, named("non-http-null"));
    AtomicInteger nullCalls = new AtomicInteger();
    Provider<String> nullScoped =
        ServletScopes.REQUEST.scope(
            nullKey,
            () -> {
              nullCalls.incrementAndGet();
              return null;
            });

    try (RequestScoper.CloseableScope scope =
        ServletScopes.scopeRequest(ImmutableMap.of()).open()) {
      assertNull(nullScoped.get());
      assertNull(nullScoped.get());
    }

    assertEquals(1, nullCalls.get());
  }

  public void testRequestScope_nonHttpRequest_contextKeyUsesSeedMap() {
    Key<HttpServletRequest> requestKey = Key.get(HttpServletRequest.class);
    AtomicInteger creatorCalls = new AtomicInteger();
    Provider<HttpServletRequest> scoped =
        ServletScopes.REQUEST.scope(
            requestKey,
            () -> {
              creatorCalls.incrementAndGet();
              return null;
            });
    HttpServletRequest seededRequest =
        newAttributeTrackingRequest(new HashMap<>(), new ArrayList<>());

    try (RequestScoper.CloseableScope scope =
        ServletScopes.scopeRequest(ImmutableMap.of(requestKey, seededRequest)).open()) {
      assertSame(seededRequest, scoped.get());
    }

    assertEquals(0, creatorCalls.get());
  }

  public void testRequestScope_lazyAttributeName_formattedOnlyOnFirstHttpRequest() {
    AtomicInteger toStringCalls = new AtomicInteger();
    CountingQualifier qualifier = newCountingQualifier("lazy-attr", toStringCalls);
    Key<String> key = Key.get(String.class, qualifier);
    Provider<String> scoped = ServletScopes.REQUEST.scope(key, () -> "value");

    assertEquals(0, toStringCalls.get());
    try (RequestScoper.CloseableScope scope =
        ServletScopes.scopeRequest(ImmutableMap.of()).open()) {
      assertEquals("value", scoped.get());
    }
    assertEquals(0, toStringCalls.get());

    HttpServletRequest request1 = newAttributeTrackingRequest(new HashMap<>(), new ArrayList<>());
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request1, request1, null).open()) {
      assertEquals("value", scoped.get());
      assertEquals("value", scoped.get());
    }
    assertEquals(1, toStringCalls.get());

    HttpServletRequest request2 = newAttributeTrackingRequest(new HashMap<>(), new ArrayList<>());
    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request2, request2, null).open()) {
      assertEquals("value", scoped.get());
    }
    assertEquals(1, toStringCalls.get());
  }

  public void testRequestScope_httpRequest_doesNotCacheCircularProxy() {
    AtomicBoolean failFirst = new AtomicBoolean(true);
    Injector injector = createCircularRequestInjector(failFirst);
    Map<String, Object> attributes = new HashMap<>();
    HttpServletRequest request = newAttributeTrackingRequest(attributes, new ArrayList<>());

    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request, request, null).open()) {
      assertThrows(ProvisionException.class, () -> injector.getInstance(CircularA.class));
      assertNull(attributes.get(Key.get(CircularA.class).toString()));

      CircularA resolved = injector.getInstance(CircularA.class);
      assertFalse(Scopes.isCircularProxy(resolved));
    }
  }

  public void testRequestScope_nonHttpRequest_doesNotCacheCircularProxy() {
    AtomicBoolean failFirst = new AtomicBoolean(true);
    Injector injector = createCircularRequestInjector(failFirst);

    try (RequestScoper.CloseableScope scope =
        ServletScopes.scopeRequest(ImmutableMap.of()).open()) {
      assertThrows(ProvisionException.class, () -> injector.getInstance(CircularA.class));

      CircularA resolved = injector.getInstance(CircularA.class);
      assertFalse(Scopes.isCircularProxy(resolved));
    }
  }

  private static Injector createCircularRequestInjector(AtomicBoolean failFirst) {
    return Guice.createInjector(
        new ServletModule() {
          @Override
          protected void configureServlets() {
            bind(AtomicBoolean.class).toInstance(failFirst);
            bind(CircularA.class).to(CircularAImpl.class).in(RequestScoped.class);
            bind(CircularB.class).to(CircularBImpl.class).in(RequestScoped.class);
          }
        });
  }

  private static CountingQualifier newCountingQualifier(String value, AtomicInteger toStringCalls) {
    return (CountingQualifier)
        Proxy.newProxyInstance(
            CountingQualifier.class.getClassLoader(),
            new Class<?>[] {CountingQualifier.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "value":
                  return value;
                case "annotationType":
                  return CountingQualifier.class;
                case "equals":
                  return args[0] instanceof CountingQualifier
                      && value.equals(((CountingQualifier) args[0]).value());
                case "hashCode":
                  return ("value".hashCode() * 127) ^ value.hashCode();
                case "toString":
                  toStringCalls.incrementAndGet();
                  return "@" + CountingQualifier.class.getName() + "(" + value + ")";
                default:
                  throw new AssertionError("Unexpected method: " + method.getName());
              }
            });
  }

  private static <T> void assertContextKeyOutOfScopeThrows(Key<T> contextKey) {
    AtomicInteger calls = new AtomicInteger();
    Provider<T> scoped =
        ServletScopes.REQUEST.scope(
            contextKey,
            () -> {
              calls.incrementAndGet();
              return null;
            });

    assertThrows(OutOfScopeException.class, scoped::get);
    assertEquals(0, calls.get());
  }

  private static void assertContextKeyBypassesRequestAttributes(Key<?> contextKey) {
    AtomicInteger calls = new AtomicInteger();
    @SuppressWarnings({"rawtypes", "unchecked"}) // testing heterogeneous context Key<?>
    Provider<Object> scoped =
        ServletScopes.REQUEST.scope((Key) contextKey, () -> "ctx-" + calls.incrementAndGet());
    List<String> seenNames = new ArrayList<>();
    HttpServletRequest request = newAttributeTrackingRequest(new HashMap<>(), seenNames);

    try (RequestScoper.CloseableScope scope =
        new GuiceFilter.Context(request, request, null).open()) {
      assertEquals("ctx-1", scoped.get());
      assertEquals("ctx-2", scoped.get());
    }

    assertTrue("Expected no request attribute access for " + contextKey, seenNames.isEmpty());
  }

  private static HttpServletRequest newAttributeTrackingRequest(
      Map<String, Object> attributes, List<String> seenAttributeNames) {
    return (HttpServletRequest)
        Proxy.newProxyInstance(
            HttpServletRequest.class.getClassLoader(),
            new Class<?>[] {HttpServletRequest.class},
            (proxy, method, args) -> {
              if (method.getName().equals("getAttribute")) {
                String attrName = (String) args[0];
                seenAttributeNames.add(attrName);
                return attributes.get(attrName);
              } else if (method.getName().equals("setAttribute")) {
                String attrName = (String) args[0];
                seenAttributeNames.add(attrName);
                attributes.put(attrName, args[1]);
                return null;
              } else {
                throw new UnsupportedOperationException("Unexpected call: " + method.getName());
              }
            });
  }
}
