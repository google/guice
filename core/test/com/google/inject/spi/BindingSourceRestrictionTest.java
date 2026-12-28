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
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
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
    public Set<? extends Class<? extends Annotation>> annotationClasses() {
      return ImmutableSet.of(CustomScan.class);
    }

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
  public void permitMapConstruction_lazyAllocationAndFinishCleanup() {
    // Unrestricted modules keep modulePermits null through push/pop/restore and hand off an empty
    // PermitMap in finish().
    BindingSourceRestriction.PermitMapConstruction unrestrictedOnly =
        new BindingSourceRestriction.PermitMapConstruction();
    ModuleSource unrestrictedSource =
        new ModuleSource(UnrestrictedScannedModule.class, unrestrictedOnly.getPermitMap());
    unrestrictedOnly.pushModule(UnrestrictedScannedModule.class, unrestrictedSource);
    assertThat(unrestrictedOnly.modulePermits).isNull();
    unrestrictedOnly.popModule();
    unrestrictedOnly.restoreCurrentModulePermits(unrestrictedSource);
    assertThat(unrestrictedOnly.currentModulePermits).isEmpty();
    assertThat(unrestrictedOnly.modulePermits).isNull();

    unrestrictedOnly.finish();
    assertThat(unrestrictedOnly.modulePermits).isNull();
    assertThat(unrestrictedOnly.currentModulePermits).isNull();
    assertThat(unrestrictedOnly.modulePermitsStack).isEmpty();
    ElementSource unrestrictedElementSource =
        new ElementSource(null, false, "test", unrestrictedSource, null);
    assertThat(unrestrictedOnly.getPermitMap().getPermits(unrestrictedElementSource)).isEmpty();
    unrestrictedOnly.getPermitMap().clear();
    assertThat(
            BindingSourceRestriction.PermitMapConstruction.isElementSourceCleared(
                unrestrictedElementSource))
        .isTrue();

    // Permitted modules allocate modulePermits on demand; restoreCurrentModulePermits() returns
    // saved permits for permitted modules and empty for unpermitted ones; finish() clears all
    // construction-time references while leaving PermitMap functional until clear().
    BindingSourceRestriction.PermitMapConstruction withPermits =
        new BindingSourceRestriction.PermitMapConstruction();
    ModuleSource plainSource =
        new ModuleSource(UnrestrictedScannedModule.class, withPermits.getPermitMap());
    withPermits.pushModule(UnrestrictedScannedModule.class, plainSource);
    assertThat(withPermits.modulePermits).isNull();
    withPermits.popModule();

    ModuleSource permittedSource = new ModuleSource(Module1.class, withPermits.getPermitMap());
    withPermits.pushModule(Module1.class, permittedSource);
    assertThat(withPermits.modulePermits)
        .containsEntry(permittedSource, ImmutableSet.of(Permit1.class));
    withPermits.popModule();

    withPermits.restoreCurrentModulePermits(permittedSource);
    assertThat(withPermits.currentModulePermits).containsExactly(Permit1.class);
    withPermits.restoreCurrentModulePermits(plainSource);
    assertThat(withPermits.currentModulePermits).isEmpty();

    withPermits.finish();
    assertThat(withPermits.modulePermits).isNull();
    assertThat(withPermits.currentModulePermits).isNull();
    assertThat(withPermits.modulePermitsStack).isEmpty();

    ElementSource permittedElementSource =
        new ElementSource(null, false, "test", permittedSource, null);
    ElementSource plainElementSource = new ElementSource(null, false, "test", plainSource, null);
    assertThat(withPermits.getPermitMap().getPermits(permittedElementSource))
        .containsExactly(Permit1.class);
    assertThat(withPermits.getPermitMap().getPermits(plainElementSource)).isEmpty();
    withPermits.getPermitMap().clear();
    assertThat(
            BindingSourceRestriction.PermitMapConstruction.isElementSourceCleared(
                permittedElementSource))
        .isTrue();
  }

  @Test
  public void unrestrictedModules_lazyPermitMapWipedAndEnforcementActive() {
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

    Module unpermittedModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(RestrictedValue.class).toInstance(new RestrictedValue("unpermitted"));
          }
        };
    assertThrows(CreationException.class, () -> Guice.createInjector(unpermittedModule));
  }

  @Test
  public void permittedScannerAndLeakedBinder_enforcesPermitsAndClearsState() {
    // Scanner-installed unannotated child module inherits @Permit1 via restoreCurrentModulePermits.
    Injector scannerInjector = Guice.createInjector(new PermittedScannerModule());
    assertThat(scannerInjector.getInstance(RestrictedValue.class).value).isEqualTo("scanned");
    assertThatInjectorIsWiped(scannerInjector);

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
    assertThrows(CreationException.class, () -> Guice.createInjector(mixedModule));

    // A leaked Binder must not keep ModuleSource keys alive via PermitMapConstruction once
    // PermitMap.clear() runs.
    LeakedPermitFixture fixture = createPermittedElementsWithLeakedBinder();
    Asserts.awaitClear(fixture.moduleSourceRef);
    Reference.reachabilityFence(fixture.leakedBinder);
  }

  @Permit1
  private static final class PermittedScannerModule extends AbstractModule {
    @Override
    protected void configure() {
      binder().scanModulesForAnnotatedMethods(new InstallingScanner("scanned"));
    }

    @CustomScan
    UnrestrictedValue triggerScan() {
      return new UnrestrictedValue("trigger");
    }
  }

  private static final class UnrestrictedScannedModule extends AbstractModule {
    @CustomScan
    UnrestrictedValue triggerScan() {
      return new UnrestrictedValue("unpermitted-trigger");
    }
  }

  private static LeakedPermitFixture createPermittedElementsWithLeakedBinder() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    List<Element> elements = Elements.getElements(new LeakingPermittedModule(leakedBinder));
    ElementSource restrictedElementSource = null;
    for (Element element : elements) {
      if (element instanceof Binding
          && ((Binding<?>) element).getKey().equals(Key.get(RestrictedValue.class))) {
        restrictedElementSource = (ElementSource) element.getSource();
        break;
      }
    }
    assertThat(restrictedElementSource).isNotNull();
    ModuleSource moduleSource = restrictedElementSource.moduleSource;
    assertThat(moduleSource.getPermitMap().getPermits(restrictedElementSource))
        .containsExactly(Permit1.class);
    moduleSource.getPermitMap().clear();
    return new LeakedPermitFixture(leakedBinder.get(), new WeakReference<>(moduleSource));
  }

  private static final class LeakedPermitFixture {
    final Binder leakedBinder;
    final WeakReference<ModuleSource> moduleSourceRef;

    LeakedPermitFixture(Binder leakedBinder, WeakReference<ModuleSource> moduleSourceRef) {
      this.leakedBinder = leakedBinder;
      this.moduleSourceRef = moduleSourceRef;
    }
  }

  @Permit1
  private static final class LeakingPermittedModule extends AbstractModule {
    private final AtomicReference<Binder> leakedBinder;

    LeakingPermittedModule(AtomicReference<Binder> leakedBinder) {
      this.leakedBinder = leakedBinder;
    }

    @Override
    protected void configure() {
      leakedBinder.set(binder());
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
