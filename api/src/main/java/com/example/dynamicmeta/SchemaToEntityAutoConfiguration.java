package com.example.dynamicmeta;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.dashboard.DashboardController;
import com.example.dynamicmeta.dashboard.DashboardGenerator;
import com.example.dynamicmeta.dashboard.DashboardPrompt;
import com.example.dynamicmeta.dashboard.DashboardSpecValidator;
import com.example.dynamicmeta.dashboard.DashboardSummarizer;
import com.example.dynamicmeta.dashboard.LlmChatClient;
import com.example.dynamicmeta.dashboard.WidgetReader;
import com.example.dynamicmeta.data.DataController;
import com.example.dynamicmeta.data.DataCorsConfiguration;
import com.example.dynamicmeta.data.DataQueryService;
import com.example.dynamicmeta.data.RelatedGroupResolver;
import com.example.dynamicmeta.data.RelationshipExpander;
import com.example.dynamicmeta.data.DataSourceDefinitions;
import com.example.dynamicmeta.data.QueryParameterParser;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceDefinitions;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.drift.DriftCheckScheduler;
import com.example.dynamicmeta.drift.DriftController;
import com.example.dynamicmeta.drift.DriftService;
import com.example.dynamicmeta.drift.SnapshotBuilder;
import com.example.dynamicmeta.drift.SnapshotStore;
import com.example.dynamicmeta.graph.GraphController;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import com.example.dynamicmeta.pages.PageController;
import com.example.dynamicmeta.pages.PageCorsConfiguration;
import com.example.dynamicmeta.pages.PageDependencyExtractor;
import com.example.dynamicmeta.pages.PageStore;
import com.example.dynamicmeta.pages.PageStatusService;
import com.example.dynamicmeta.llm.LlmController;
import com.example.dynamicmeta.llm.LlmTools;
import com.example.dynamicmeta.llm.SchemaSummary;

import javax.sql.DataSource;

@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnClass(DataSource.class)
@ConditionalOnSingleCandidate(DataSource.class)
@ConditionalOnProperty(prefix = "schema-to-entity", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(SchemaToEntityProperties.class)
public class SchemaToEntityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    ConnectionPolicy connectionPolicy(SchemaToEntityProperties properties) {
        return new ConnectionPolicy(
                properties.getAllowedHosts(),
                properties.isAllowEmbeddedDatabases());
    }

    @Bean
    @ConditionalOnMissingBean
    JdbcConnectionFactory jdbcConnectionFactory(SchemaToEntityProperties properties) {
        return new JdbcConnectionFactory(
                properties.getConnectTimeout(),
                properties.getSocketTimeout());
    }

    @Bean
    @ConditionalOnMissingBean
    ConnectionStringParser connectionStringParser() {
        return new ConnectionStringParser();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled")
    SourceDefinitions dataSourceDefinitions(
            SchemaToEntityProperties properties,
            ConnectionStringParser parser,
            ConnectionPolicy policy) {
        return new SourceDefinitions(DataSourceDefinitions.from(properties, parser, policy));
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled")
    SourceRegistry sourceRegistry(
            SourceDefinitions definitions,
            JdbcConnectionFactory jdbcConnectionFactory,
            ConnectionStringParser parser,
            SchemaToEntityProperties properties) {
        return new SourceRegistry(definitions.definitions(), jdbcConnectionFactory, parser,
                properties.getConnectTimeout());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled")
    SchemaCache schemaCache(
            SourceRegistry sourceRegistry,
            SchemaDiscoveryService schemaDiscoveryService,
            SchemaToEntityProperties properties) {
        return new SchemaCache(sourceRegistry, schemaDiscoveryService, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled")
    QueryParameterParser queryParameterParser(SchemaToEntityProperties properties) {
        return new QueryParameterParser(properties);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled")
    DataQueryService dataQueryService(
            SourceRegistry sourceRegistry,
            SchemaCache schemaCache,
            QueryParameterParser queryParameterParser,
            SchemaToEntityProperties properties,
            ObjectProvider<RelationshipExpander> relationshipExpander,
            ObjectProvider<RelatedGroupResolver> relatedGroupResolver) {
        return new DataQueryService(
                sourceRegistry, schemaCache, queryParameterParser, properties,
                relationshipExpander::getIfAvailable, relatedGroupResolver::getIfAvailable);
    }

    @Bean
    @ConditionalOnMissingBean
    SchemaDiscoveryService schemaDiscoveryService(
            DataSource dataSource,
            SchemaToEntityProperties properties,
            ConnectionPolicy policy,
            JdbcConnectionFactory jdbcConnectionFactory) {
        return new SchemaDiscoveryService(dataSource, properties, policy, jdbcConnectionFactory);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.web.bind.annotation.RestController")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "web-enabled", matchIfMissing = true)
    static class WebConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SchemaDiscoveryController schemaDiscoveryController(
                SchemaDiscoveryService service) {
            return new SchemaDiscoveryController(service);
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled",
                havingValue = "true")
        DataController dataController(DataQueryService queryService) {
            return new DataController(queryService);
        }

        /**
         * DA-007: browser access to the read-only data endpoints only. The
         * mapping is path-scoped, so admin endpoints such as
         * {@code /api/schema/extract} and {@code /api/graph/**} are
         * unaffected.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled",
                havingValue = "true")
        DataCorsConfiguration dataCorsConfiguration(SchemaToEntityProperties properties) {
            return new DataCorsConfiguration(properties);
        }

        /** Page documents and their independently scoped browser access are opt-in. */
        @Configuration(proxyBeanMethods = false)
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "pages-enabled",
                havingValue = "true")
        static class PageConfiguration {

            @Bean
            @ConditionalOnMissingBean
            PageStore pageStore(SchemaToEntityProperties properties) {
                return new PageStore(properties.getPagesDir());
            }

            @Bean
            @ConditionalOnMissingBean
            PageDependencyExtractor pageDependencyExtractor() {
                return new PageDependencyExtractor();
            }

            @Bean
            @ConditionalOnMissingBean
            PageStatusService pageStatusService(ObjectProvider<SchemaCache> schemaCache,
                    PageDependencyExtractor pageDependencyExtractor) {
                return new PageStatusService(schemaCache.getIfAvailable(), pageDependencyExtractor);
            }

            @Bean
            @ConditionalOnMissingBean
            PageController pageController(PageStore pageStore,
                    PageDependencyExtractor pageDependencyExtractor,
                    PageStatusService pageStatusService) {
                return new PageController(pageStore, pageDependencyExtractor, pageStatusService);
            }

            @Bean
            @ConditionalOnMissingBean
            PageCorsConfiguration pageCorsConfiguration(SchemaToEntityProperties properties) {
                return new PageCorsConfiguration(properties);
            }
        }

        /**
         * GR-007: the combined document and overlay editing. The graph reads
         * the same discovered schemas the data API caches, so it also needs
         * {@code data-api-enabled}; the endpoints are admin endpoints and get
         * no CORS mapping. {@code graph-enabled} is off by default because
         * the document names every source and accepts edits.
         */
        @Configuration(proxyBeanMethods = false)
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "graph-enabled",
                havingValue = "true")
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled",
                havingValue = "true")
        static class GraphConfiguration {

            @Bean
            @ConditionalOnMissingBean
            OverlayStore overlayStore(SchemaToEntityProperties properties) {
                return new OverlayStore(properties.getOverlayFile());
            }

            @Bean
            @ConditionalOnMissingBean
            SchemaGraphBuilder schemaGraphBuilder(SourceRegistry sourceRegistry,
                    SchemaCache schemaCache) {
                return new SchemaGraphBuilder(sourceRegistry, schemaCache);
            }

            @Bean
            @ConditionalOnMissingBean
            RelationshipExpander relationshipExpander(SchemaGraphBuilder schemaGraphBuilder,
                    OverlayStore overlayStore) {
                return new RelationshipExpander(schemaGraphBuilder, overlayStore);
            }

            /**
             * RG-002: related aggregate groups resolve through the graph, so
             * this bean exists exactly where a usable relationship can be
             * found. The data API takes it optionally and rejects related
             * groups when the graph is off.
             */
            @Bean
            @ConditionalOnMissingBean
            RelatedGroupResolver relatedGroupResolver(RelationshipExpander relationshipExpander,
                    SchemaCache schemaCache) {
                return new RelatedGroupResolver(relationshipExpander, schemaCache);
            }

            @Bean
            @ConditionalOnMissingBean
            GraphController graphController(SchemaGraphBuilder schemaGraphBuilder,
                    OverlayStore overlayStore) {
                return new GraphController(schemaGraphBuilder, overlayStore);
            }

            @Bean
            @ConditionalOnMissingBean
            @ConditionalOnProperty(prefix = "schema-to-entity", name = "llm-enabled",
                    havingValue = "true")
            SchemaSummary schemaSummary(SchemaGraphBuilder schemaGraphBuilder,
                    OverlayStore overlayStore, SchemaCache schemaCache,
                    SourceRegistry sourceRegistry, SchemaToEntityProperties properties) {
                return new SchemaSummary(schemaGraphBuilder, overlayStore, schemaCache,
                        sourceRegistry, properties);
            }

            @Bean
            @ConditionalOnMissingBean
            @ConditionalOnProperty(prefix = "schema-to-entity", name = "llm-enabled",
                    havingValue = "true")
            LlmTools llmTools(SchemaGraphBuilder schemaGraphBuilder, OverlayStore overlayStore,
                    DataQueryService dataQueryService, SchemaSummary schemaSummary) {
                return new LlmTools(schemaGraphBuilder, overlayStore, dataQueryService,
                        schemaSummary);
            }

            @Bean
            @ConditionalOnMissingBean
            @ConditionalOnProperty(prefix = "schema-to-entity", name = "llm-enabled",
                    havingValue = "true")
            LlmController llmController(SchemaSummary schemaSummary) {
                return new LlmController(schemaSummary);
            }

            /**
             * DR-007: the drift review endpoints live under
             * {@code /api/graph/drift} and carry the graph's gating, admin
             * standing and error shape. They read reports the
             * {@link DriftService} bean from the drift configuration
             * remembered or checked, and move overlay edits on a confirmed
             * rename, so they need the service, the registry it checks and
             * the overlay store the graph edits.
             */
            @Bean
            @ConditionalOnMissingBean
            DriftController driftController(DriftService driftService,
                    SourceRegistry sourceRegistry, OverlayStore overlayStore) {
                return new DriftController(driftService, sourceRegistry, overlayStore);
            }

            /**
             * DB-005: ask a question, get a dashboard. The generation needs
             * the schema summary the LLM feature registers (the prompt lists
             * every source), the cached schemas the data API validates
             * against — both already required by this configuration — and the
             * chat client, so it is additionally registered by
             * {@code dashboard-enabled}, which is off by default like every
             * LLM feature.
             */
            @Configuration(proxyBeanMethods = false)
            @ConditionalOnProperty(prefix = "schema-to-entity", name = "dashboard-enabled",
                    havingValue = "true")
            @ConditionalOnProperty(prefix = "schema-to-entity", name = "llm-enabled",
                    havingValue = "true")
            static class DashboardConfiguration {

                @Bean
                @ConditionalOnMissingBean
                DashboardSpecValidator dashboardSpecValidator(SchemaCache schemaCache,
                        QueryParameterParser queryParameterParser,
                        ObjectProvider<RelatedGroupResolver> relatedGroupResolver,
                        SchemaToEntityProperties properties) {
                    return new DashboardSpecValidator(schemaCache, queryParameterParser,
                            properties.isGraphEnabled()
                                    ? relatedGroupResolver.getIfAvailable() : null);
                }

                @Bean
                @ConditionalOnMissingBean
                LlmChatClient llmChatClient(SchemaToEntityProperties properties) {
                    return new LlmChatClient(properties);
                }

                @Bean
                @ConditionalOnMissingBean
                DashboardPrompt dashboardPrompt(SchemaSummary schemaSummary) {
                    return new DashboardPrompt(schemaSummary, Clock.systemUTC());
                }

                @Bean
                @ConditionalOnMissingBean
                DashboardGenerator dashboardGenerator(LlmChatClient llmChatClient,
                        DashboardPrompt dashboardPrompt,
                        DashboardSpecValidator dashboardSpecValidator,
                        ObjectProvider<SchemaGraphBuilder> schemaGraphBuilder,
                        ObjectProvider<OverlayStore> overlayStore) {
                    return new DashboardGenerator(llmChatClient, dashboardPrompt,
                            dashboardSpecValidator, schemaGraphBuilder.getIfAvailable(),
                            overlayStore.getIfAvailable());
                }

                /**
                 * SM-003: the summarizer itself is cheap to hold; the
                 * {@code dashboard-summaries-enabled} switch is checked by the
                 * controller so the summary endpoint answers 404 while it is
                 * off, rather than the mapping coming and going with the flag.
                 */
                @Bean
                @ConditionalOnMissingBean
                DashboardSummarizer dashboardSummarizer(DashboardSpecValidator dashboardSpecValidator,
                        DataQueryService dataQueryService, LlmChatClient llmChatClient) {
                    return new DashboardSummarizer(dashboardSpecValidator,
                            WidgetReader.through(dataQueryService), llmChatClient);
                }

                @Bean
                @ConditionalOnMissingBean
                DashboardController dashboardController(DashboardGenerator dashboardGenerator,
                        DashboardSummarizer dashboardSummarizer,
                        SchemaToEntityProperties properties) {
                    return new DashboardController(dashboardGenerator, dashboardSummarizer,
                            properties);
                }
            }
        }
    }

    /**
     * DR-004: drift detection compares a source's schema with its accepted
     * baseline. It reads the same discovered schemas the data API caches, so it
     * needs {@code data-api-enabled}, and it is part of the graph's review
     * workflow, so it is registered with {@code graph-enabled}. Nothing here
     * writes to a source database: the only files written are the baseline
     * snapshots under {@code schema-to-entity.snapshot-dir}.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "graph-enabled",
            havingValue = "true")
    @ConditionalOnProperty(prefix = "schema-to-entity", name = "data-api-enabled",
            havingValue = "true")
    static class DriftConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SnapshotStore snapshotStore(SchemaToEntityProperties properties) {
            return new SnapshotStore(properties.getSnapshotDir());
        }

        @Bean
        @ConditionalOnMissingBean
        SnapshotBuilder snapshotBuilder() {
            return new SnapshotBuilder();
        }

        /**
         * DR-005: the service also reports what each change affects, which it
         * reads from the overlay. The overlay store is taken when the graph's web
         * configuration registered one — drift needs {@code graph-enabled}, not the
         * servlet conditions the graph endpoints do — and a service without it
         * still reports the baseline foreign keys each change uses.
         */
        @Bean
        @ConditionalOnMissingBean
        DriftService driftService(SourceRegistry sourceRegistry, SchemaCache schemaCache,
                SnapshotBuilder snapshotBuilder, SnapshotStore snapshotStore,
                ObjectProvider<OverlayStore> overlayStore,
                ObjectProvider<PageStore> pageStore,
                ObjectProvider<PageDependencyExtractor> pageDependencyExtractor,
                SchemaToEntityProperties properties) {
            return new DriftService(sourceRegistry, schemaCache, snapshotBuilder, snapshotStore,
                    overlayStore.getIfAvailable(),
                    properties.isPagesEnabled() ? pageStore.getIfAvailable() : null,
                    properties.isPagesEnabled() ? pageDependencyExtractor.getIfAvailable() : null,
                    Clock.systemUTC());
        }

        /**
         * The periodic check exists only when an interval is configured; unset
         * (the default) means drift is checked on demand only. One daemon thread
         * starts after the context is ready and is stopped when it closes.
         */
        @Bean(initMethod = "start", destroyMethod = "stop")
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "schema-to-entity", name = "drift-check-interval")
        DriftCheckScheduler driftCheckScheduler(DriftService driftService,
                SchemaToEntityProperties properties) {
            return new DriftCheckScheduler(driftService, properties.getDriftCheckInterval());
        }
    }
}
