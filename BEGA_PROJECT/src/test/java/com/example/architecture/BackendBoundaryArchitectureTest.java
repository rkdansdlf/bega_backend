package com.example.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class BackendBoundaryArchitectureTest {

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.example");

    @Test
    void commonRateLimitMustNotDependOnAuthImplementations() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.common.ratelimit..")
                .should().dependOnClassesThat().resideInAPackage("com.example.auth..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void ticketAnalysisServiceMustNotOwnAiTransport() {
        ArchRule rule = noClasses()
                .that().haveFullyQualifiedName("com.example.kbo.service.TicketAnalysisService")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.ai.config..",
                        "org.springframework.web.reactive.function.client..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void stadiumAdminControllerMustNotDependOnPersistence() {
        ArchRule rule = noClasses()
                .that().haveFullyQualifiedName("com.example.stadium.controller.StadiumAdminController")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.stadium.repository..",
                        "com.example.stadium.entity..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void reissueControllerMustNotDependOnPersistence() {
        ArchRule rule = noClasses()
                .that().haveFullyQualifiedName("com.example.auth.controller.ReissueController")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.auth.repository..",
                        "com.example.auth.entity..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void seatViewClassificationServiceMustNotOwnAiTransport() {
        ArchRule rule = noClasses()
                .that().haveFullyQualifiedName(
                        "com.example.BegaDiary.Service.SeatViewClassificationService")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.ai.config..",
                        "org.springframework.web.reactive.function.client..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void moderationServiceMustNotOwnAiTransport() {
        ArchRule rule = noClasses()
                .that().haveFullyQualifiedName("com.example.common.service.AIModerationService")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.ai.config..",
                        "org.springframework.web.client..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void homepageMustNotDependOnMateImplementations() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.homepage..")
                .should().dependOnClassesThat().resideInAPackage("com.example.mate..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void mediaMustNotDependOnMateImplementations() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.media..")
                .should().dependOnClassesThat().resideInAPackage("com.example.mate..");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void reactiveMethodsMustNotBeAnnotatedWithSpringTransactional() {
        ArchRule rule = noMethods()
                .that().haveRawReturnType(Mono.class)
                .or().haveRawReturnType(Flux.class)
                .should().beAnnotatedWith(Transactional.class)
                .orShould().beDeclaredInClassesThat().areAnnotatedWith(Transactional.class)
                .because("Servlet @Transactional commits before reactive Mono/Flux pipelines subscribe.");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void productionCodeMustNotCallCompletableFutureSupplyAsyncWithoutExecutor() {
        ArchRule rule = noClasses()
                .should().callMethod(CompletableFuture.class, "supplyAsync", Supplier.class)
                .because("Pass a dedicated bounded ExecutorService instead of ForkJoinPool.commonPool().");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void productionCodeMustNotCallCompletableFutureRunAsyncWithoutExecutor() {
        ArchRule rule = noClasses()
                .should().callMethod(CompletableFuture.class, "runAsync", Runnable.class)
                .because("Pass a dedicated bounded ExecutorService instead of ForkJoinPool.commonPool().");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void transactionalMethodsMustNotInvokeHttpClientsDirectly() {
        ArchCondition<JavaMethod> notCallHttpClients = new ArchCondition<>("not invoke HTTP clients directly") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                for (JavaMethodCall call : method.getMethodCallsFromSelf()) {
                    String targetOwnerName = call.getTargetOwner().getName();
                    if (isHttpClientTarget(targetOwnerName)) {
                        events.add(SimpleConditionEvent.violated(
                                method,
                                method.getFullName() + " invokes HTTP client " + call.getDescription()));
                    }
                }
            }
        };

        ArchRule rule = methods()
                .that().areAnnotatedWith(Transactional.class)
                .or().areDeclaredInClassesThat().areAnnotatedWith(Transactional.class)
                .or().areAnnotatedWith(jakarta.transaction.Transactional.class)
                .or().areDeclaredInClassesThat().areAnnotatedWith(jakarta.transaction.Transactional.class)
                .should(notCallHttpClients)
                .because("Keep remote HTTP I/O outside @Transactional boundaries to avoid holding DB connections.");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void asyncAnnotationsMustSpecifyExplicitExecutorBeanName() {
        ArchCondition<JavaMethod> specifyExplicitExecutorOnMethod =
                new ArchCondition<>("specify an explicit executor bean name on @Async") {
                    @Override
                    public void check(JavaMethod method, ConditionEvents events) {
                        Async annotation = method.getAnnotationOfType(Async.class);
                        if (annotation.value() == null || annotation.value().isBlank()) {
                            events.add(SimpleConditionEvent.violated(
                                    method,
                                    method.getFullName()
                                            + " declares @Async without an explicit executor bean name"));
                        }
                    }
                };

        ArchCondition<JavaClass> specifyExplicitExecutorOnClass =
                new ArchCondition<>("specify an explicit executor bean name on @Async") {
                    @Override
                    public void check(JavaClass javaClass, ConditionEvents events) {
                        Async annotation = javaClass.getAnnotationOfType(Async.class);
                        if (annotation.value() == null || annotation.value().isBlank()) {
                            events.add(SimpleConditionEvent.violated(
                                    javaClass,
                                    javaClass.getName()
                                            + " declares @Async without an explicit executor bean name"));
                        }
                    }
                };

        ArchRule methodRule = methods()
                .that().areAnnotatedWith(Async.class)
                .should(specifyExplicitExecutorOnMethod)
                .allowEmptyShould(true)
                .because("Specify a dedicated bounded TaskExecutor bean name on @Async instead of relying on the default executor.");

        ArchRule classRule = classes()
                .that().areAnnotatedWith(Async.class)
                .should(specifyExplicitExecutorOnClass)
                .allowEmptyShould(true)
                .because("Specify a dedicated bounded TaskExecutor bean name on @Async instead of relying on the default executor.");

        methodRule.check(PRODUCTION_CLASSES);
        classRule.check(PRODUCTION_CLASSES);
    }

    private static boolean isHttpClientTarget(String targetOwnerName) {
        return targetOwnerName.equals("org.springframework.web.reactive.function.client.WebClient")
                || targetOwnerName.startsWith("org.springframework.web.reactive.function.client.WebClient$")
                || targetOwnerName.equals("org.springframework.web.client.RestClient")
                || targetOwnerName.startsWith("org.springframework.web.client.RestClient$")
                || targetOwnerName.equals("org.springframework.web.client.RestTemplate")
                || targetOwnerName.equals("java.net.http.HttpClient");
    }
}
