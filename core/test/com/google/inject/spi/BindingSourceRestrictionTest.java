package com.google.inject.spi;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Asserts;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.CreationException;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Provides;
import com.google.inject.RestrictedBindingSource;
import com.google.inject.util.Modules;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import jakarta.inject.Named;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests for the cleanup of {@link BindingSourceRestriction} data after enforcement.
 *
 * <p>The rest of this class is tested through the public {@code RestrictedBindingSource} API it's
 * implementing.
 *
 * @author vzm@google.com (Vladimir Makaric)
 */
@RunWith(JUnit4.class)
public final class BindingSourceRestrictionTest {

  @RestrictedBindingSource.Permit
  @Retention(RetentionPolicy.RUNTIME)
  @interface Permit1 {}

  @RestrictedBindingSource.Permit
  @Retention(RetentionPolicy.RUNTIME)
  @interface Permit2 {}

  @RestrictedBindingSource.Permit
  @Retention(RetentionPolicy.RUNTIME)
  @interface Permit3 {}

  @Retention(RetentionPolicy.RUNTIME)
  @interface CustomScan {}

  static final class UnrestrictedValue {
    final String value;

    UnrestrictedValue(String value) {
      this.value = value;
    }
  }

  @RestrictedBindingSource(
      explanation = "Restricted for testing.",
      permits = {Permit1.class})
  static final class RestrictedValue {
    final String value;

    RestrictedValue(String value) {
      this.value = value;
    }
  }

  static final class ChildRestrictedBindingModule extends AbstractModule {
    private final String value;

    ChildRestrictedBindingModule(String value) {
      this.value = value;
    }

    @Override
    protected void configure() {
      bind(RestrictedValue.class).toInstance(new RestrictedValue(value));
    }
  }

  static final class InstallingScanner extends ModuleAnnotatedMethodScanner {
    private final String value;

    InstallingScanner(String value) {
      this.value = value;
    }

    @Override
    public ImmutableSet<Class<? extends Annotation>> annotationClasses() {
      return ImmutableSet.of(CustomScan.class);
    }

    @SuppressWarnings("CanIgnoreReturnValueSuggester") // overrides ModuleAnnotatedMethodScanner
    @Override
    public <T> Key<T> prepareMethod(
        Binder binder, Annotation annotation, Key<T> key, InjectionPoint injectionPoint) {
      // Install an unannotated child module so BindingSourceRestriction exercises
      // restoreCurrentModulePermits() + pushModule() inheritance during module scanning.
      binder.install(new ChildRestrictedBindingModule(value));
      return key;
    }
  }

  @Permit1
  static class Module1 extends AbstractModule {
    @Provides
    @Named("1")
    String provideFoo() {
      return "foo";
    }
  }

  @Permit2
  static class Module2 extends AbstractModule {
    @Provides
    @Named("2")
    String provideFoo2() {
      return "foo2";
    }

    @Override
    protected void configure() {
      install(new Module1());
    }
  }

  @Permit3
  static class Module3 extends AbstractModule {
    @Override
    protected void configure() {
      install(new Module2());
    }
  }

  @Test
  public void singleBinder() throws Exception {
    assertThatInjectorIsWiped(Guice.createInjector(new Module3()));
  }

  @Test
  public void multipleNestedBinders() throws Exception {
    assertThatInjectorIsWiped(
        Guice.createInjector(
            Modules.override(
                    Modules.override(new Module3())
                        .with(
                            new AbstractModule() {
                              @Provides
                              @Named("2")
                              String provideFoo2() {
                                return "foo2.1";
                              }
                            }))
                .with(
                    new AbstractModule() {
                      @Provides
                      @Named("1")
                      String provideFoo() {
                        return "foo1.1";
                      }
                    })));
  }

  @Test
  public void unrestrictedModule_bindsAndWipesElementSourcePermits() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(UnrestrictedValue.class).toInstance(new UnrestrictedValue("plain"));
              }
            });
    assertThat(injector.getInstance(UnrestrictedValue.class).value).isEqualTo("plain");
    assertThatInjectorIsWiped(injector);
  }

  @Test
  public void restrictedBinding_withoutPermitThrowsCreationException() {
    Module unpermittedModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(RestrictedValue.class).toInstance(new RestrictedValue("unpermitted"));
          }
        };
    CreationException e =
        assertThrows(CreationException.class, () -> Guice.createInjector(unpermittedModule));
    Asserts.assertContains(e.getMessage(), "Unable to bind key:", "@RestrictedBindingSource");
  }

  @Test
  public void permittedScanner_inheritsPermitForInstalledChildModule() {
    // Scanner-installed unannotated child module inherits @Permit1 via restoreCurrentModulePermits.
    Injector scannerInjector = Guice.createInjector(new PermittedScannerModule());
    assertThat(scannerInjector.getInstance(RestrictedValue.class).value).isEqualTo("scanned");
    assertThatInjectorIsWiped(scannerInjector);
  }

  @Test
  public void permittedModuleFollowedByUnpermittedScan_resetsCurrentModulePermits() {
    // When a permitted module populates modulePermits, scanning an unpermitted module in the same
    // injector must reset currentModulePermits to empty rather than leaking Permit1.
    Module mixedModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().scanModulesForAnnotatedMethods(new InstallingScanner("leaked-permit"));
            install(new Module1());
            install(new UnrestrictedScannedModule());
          }
        };
    CreationException e =
        assertThrows(CreationException.class, () -> Guice.createInjector(mixedModule));
    Asserts.assertContains(e.getMessage(), "Unable to bind key:", "@RestrictedBindingSource");
  }

  @Test
  public void leakedBinder_doesNotRetainPermitMapWithoutPermitMapClear() {
    // Even without calling PermitMap.clear(), PermitMapConstruction.finish() must null its
    // permitMap reference so a leaked Binder cannot keep PermitMap or ModuleSource alive.
    LeakedPermitFixture fixture =
        createPermittedElementsWithLeakedBinder(
            /* clearPermitMap= */ false, /* leakSourceClones= */ false);
    try {
      Asserts.awaitClear(fixture.permitMapRef);
      Asserts.awaitClear(fixture.moduleSourceRef);
    } finally {
      Reference.reachabilityFence(fixture.leakedBinders);
    }
  }

  @Test
  public void leakedCloneBinders_doNotRetainPermitMapWithoutPermitMapClear() {
    // Leaked skipSources() / withSource() clones created during Elements.getElements() must also
    // release their ActiveModuleSource references in releaseInternalState().
    LeakedPermitFixture fixture =
        createPermittedElementsWithLeakedBinder(
            /* clearPermitMap= */ false, /* leakSourceClones= */ true);
    try {
      Asserts.awaitClear(fixture.permitMapRef);
      Asserts.awaitClear(fixture.moduleSourceRef);
    } finally {
      Reference.reachabilityFence(fixture.leakedBinders);
    }
  }

  @Test
  public void leakedBinder_doesNotRetainModuleSourceAfterPermitMapClear() {
    // A leaked Binder must not keep ModuleSource keys alive via PermitMapConstruction once
    // PermitMap.clear() runs.
    LeakedPermitFixture fixture =
        createPermittedElementsWithLeakedBinder(
            /* clearPermitMap= */ true, /* leakSourceClones= */ false);
    try {
      Asserts.awaitClear(fixture.moduleSourceRef);
    } finally {
      Reference.reachabilityFence(fixture.leakedBinders);
    }
  }

  @Test
  public void getPermits_afterClearThrowsNullPointerException() {
    List<Element> elements =
        Elements.getElements(
            new LeakingPermittedModule(new ArrayList<>(), /* leakSourceClones= */ false));
    ElementSource restrictedElementSource = findRestrictedElementSource(elements);
    BindingSourceRestriction.PermitMap permitMap =
        restrictedElementSource.moduleSource.getPermitMap();
    permitMap.clear();
    assertThrows(NullPointerException.class, () -> permitMap.getPermits(restrictedElementSource));
  }

  @Permit1
  private static final class PermittedScannerModule extends AbstractModule {
    @Override
    protected void configure() {
      binder().scanModulesForAnnotatedMethods(new InstallingScanner("scanned"));
    }

    @SuppressWarnings("unused") // invoked reflectively by InstallingScanner
    @CustomScan
    UnrestrictedValue triggerScan() {
      return new UnrestrictedValue("trigger");
    }
  }

  private static final class UnrestrictedScannedModule extends AbstractModule {
    @SuppressWarnings("unused") // invoked reflectively by InstallingScanner
    @CustomScan
    UnrestrictedValue triggerScan() {
      return new UnrestrictedValue("unpermitted-trigger");
    }
  }

  private static ElementSource findRestrictedElementSource(List<Element> elements) {
    for (Element element : elements) {
      if (element instanceof Binding
          && ((Binding<?>) element).getKey().equals(Key.get(RestrictedValue.class))) {
        ElementSource source = (ElementSource) element.getSource();
        assertThat(source).isNotNull();
        return source;
      }
    }
    throw new AssertionError("RestrictedValue binding not found");
  }

  private static LeakedPermitFixture createPermittedElementsWithLeakedBinder(
      boolean clearPermitMap, boolean leakSourceClones) {
    List<Binder> leakedBinders = new ArrayList<>();
    List<Element> elements =
        Elements.getElements(new LeakingPermittedModule(leakedBinders, leakSourceClones));
    ElementSource restrictedElementSource = findRestrictedElementSource(elements);
    ModuleSource moduleSource = restrictedElementSource.moduleSource;
    BindingSourceRestriction.PermitMap permitMap = moduleSource.getPermitMap();
    assertThat(permitMap.getPermits(restrictedElementSource)).containsExactly(Permit1.class);
    if (clearPermitMap) {
      permitMap.clear();
    }
    return new LeakedPermitFixture(
        leakedBinders, new WeakReference<>(moduleSource), new WeakReference<>(permitMap));
  }

  private static final class LeakedPermitFixture {
    final List<Binder> leakedBinders;
    final WeakReference<ModuleSource> moduleSourceRef;
    final WeakReference<BindingSourceRestriction.PermitMap> permitMapRef;

    LeakedPermitFixture(
        List<Binder> leakedBinders,
        WeakReference<ModuleSource> moduleSourceRef,
        WeakReference<BindingSourceRestriction.PermitMap> permitMapRef) {
      this.leakedBinders = leakedBinders;
      this.moduleSourceRef = moduleSourceRef;
      this.permitMapRef = permitMapRef;
    }
  }

  @Permit1
  private static final class LeakingPermittedModule extends AbstractModule {
    private final List<Binder> leakedBinders;
    private final boolean leakSourceClones;

    LeakingPermittedModule(List<Binder> leakedBinders, boolean leakSourceClones) {
      this.leakedBinders = leakedBinders;
      this.leakSourceClones = leakSourceClones;
    }

    @Override
    protected void configure() {
      if (leakSourceClones) {
        leakedBinders.add(binder().skipSources(LeakingPermittedModule.class));
        leakedBinders.add(binder().withSource("clone-source"));
      } else {
        leakedBinders.add(binder());
      }
      bind(RestrictedValue.class).toInstance(new RestrictedValue("permitted"));
    }
  }

  void assertThatInjectorIsWiped(Injector injector) {
    for (Element element : injector.getElements()) {
      Object source = element.getSource();
      if (source instanceof ElementSource) {
        assertThatTheElementSourceChainIsWiped((ElementSource) source);
      }
    }
  }

  void assertThatTheElementSourceChainIsWiped(ElementSource elementSource) {
    while (elementSource != null) {
      assertThat(
              BindingSourceRestriction.PermitMapConstruction.isElementSourceCleared(elementSource))
          .isTrue();
      elementSource = elementSource.getOriginalElementSource();
    }
  }
}
