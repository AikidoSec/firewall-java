package mongo;

import static org.junit.jupiter.api.Assertions.*;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack.DetectedAttackEvent;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.OperationKind;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.BsonDocument;
import org.bson.BsonReader;
import org.bson.BsonString;
import org.bson.BsonWriter;
import org.bson.Document;
import org.bson.codecs.Codec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.EncoderContext;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

class MongoReadInterceptionTest {
    private static final String COLLECTION = "users";
    private static final String EMAIL = "reader@example.com";
    private static final String FIND = "MongoCollection.find";
    private static final String COUNT = "MongoCollection.countDocuments";
    private static final Map<String, String> OPERATORS = Map.of("$eq", EMAIL);
    private final List<String> commands = new ArrayList<>();
    private MongoClient client;
    private MongoDatabase database;
    private MongoCollection<Document> collection;
    private MongoTemplate template;

    @BeforeEach
    void setUp() {
        var settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(
                        "mongodb://root:example@localhost:27017/?authSource=admin&serverSelectionTimeoutMS=5000"))
                .addCommandListener(new CommandListener() {
                    @Override
                    public void commandStarted(CommandStartedEvent event) {
                        commands.add(event.getCommandName());
                    }
                })
                .build();
        client = MongoClients.create(settings);
        database = client.getDatabase("zen_mongo_read_" + UUID.randomUUID());
        collection = database.getCollection(COLLECTION);
        template = new MongoTemplate(client, database.getName());
        collection.insertOne(new Document("email", EMAIL));
        resetObservations();
    }

    @AfterEach
    void cleanUp() {
        Context.reset();
        ServiceConfigStore.updateBlocking(false);
        resetObservations();
        if (client != null) {
            try (var connection = client) {
                database.drop();
            }
        }
    }

    @Test
    void directFindUsesTheCollectionCodecAndBlocksBeforeSending() throws InterruptedException {
        var registry = CodecRegistries.fromRegistries(
                CodecRegistries.fromCodecs(new EmailCodec()), collection.getCodecRegistry());
        var configuredCollection = collection.withCodecRegistry(registry);
        Runnable read = () -> assertNotNull(configuredCollection
                .find(new Document("email", new Document("$eq", new Email(EMAIL))))
                .first());

        var context = new SpringContextObject();
        context.setBody(Map.of("email", OPERATORS));
        Context.set(context);
        assertMonitorAndBlock(read, FIND, "find");
    }

    @Test
    void springExistsUsesTheCapturedRequestBodyAndBlocksBeforeSending() throws InterruptedException {
        Context.set(new SpringContextObject());
        var controller = new ExistsController(template);
        // Spring Data 4.3.4 uses countDocuments, which sends an aggregate command on the wire.
        assertMonitorAndBlock(() -> assertTrue(controller.exists(Map.of("email", OPERATORS))), COUNT, "aggregate");
    }

    @Test
    void springReadsMatchLargeIntegersConvertedToStrings() {
        var context = new SpringContextObject();
        var operators = Map.of("$ne", new BigInteger("99999999999999999999"));
        context.setBody(Map.of("email", operators));
        Context.set(context);
        var query = Query.query(Criteria.where("email").is(operators));

        ServiceConfigStore.updateBlocking(false);
        assertTrue(template.exists(query, User.class));
        assertEquals(List.of("aggregate"), commands);
        assertOperation(COUNT, 1, 1, 0);

        resetObservations();
        ServiceConfigStore.updateBlocking(true);
        assertThrows(NoSQLInjectionException.class, () -> template.exists(query, User.class));
        assertTrue(commands.isEmpty());
        assertOperation(COUNT, 1, 1, 1);

        for (Runnable read : List.<Runnable>of(
                () -> assertEquals(1, template.find(query, User.class).size()),
                () -> assertNotNull(template.findOne(query, User.class)))) {
            resetObservations();
            ServiceConfigStore.updateBlocking(false);
            read.run();
            assertEquals(List.of("find"), commands);
            assertOperation(FIND, 1, 1, 0);

            resetObservations();
            ServiceConfigStore.updateBlocking(true);
            assertThrows(NoSQLInjectionException.class, read::run);
            assertTrue(commands.isEmpty());
            assertOperation(FIND, 1, 1, 1);
        }
    }

    @Test
    void springExistsScansTypedBodiesAndTheirAsyncSnapshots() {
        var request = new SpringMVCContextObject(
                "POST",
                new StringBuffer("http://localhost/users"),
                "127.0.0.1",
                Map.of(),
                new HashMap<>(),
                new HashMap<>(),
                null);
        var password = new Object[] {OPERATORS};
        request.setBody(new LoginRequest(password));
        var snapshot = request.copyForAsyncTask().copyForAsyncTask();
        ServiceConfigStore.updateBlocking(true);

        for (var context : List.of(request, snapshot)) {
            resetObservations();
            Context.set(context);
            assertThrows(
                    NoSQLInjectionException.class,
                    () -> template.exists(Query.query(Criteria.where("email").is(OPERATORS)), User.class));
            assertTrue(commands.isEmpty());
            assertOperation(COUNT, 1, 1, 1);
            password[0] = "changed after capturing the snapshot";
        }
    }

    @Test
    void ordinaryReadsAndApplicationOperatorsStillWorkInBlockingMode() {
        var context = new SpringContextObject();
        context.setBody(Map.of("email", EMAIL));
        Context.set(context);
        ServiceConfigStore.updateBlocking(true);

        assertNotNull(collection.find(Filters.eq("email", EMAIL)).first());
        assertTrue(template.exists(Query.query(Criteria.where("email").is(EMAIL)), User.class));
        assertNotNull(collection
                .find(new Document("email", new Document("$eq", EMAIL)))
                .first());
        assertTrue(template.exists(Query.query(Criteria.where("email").is(OPERATORS)), User.class));
        assertEquals(List.of("find", "aggregate", "find", "aggregate"), commands);
        assertEquals(0, AttackQueue.getSize());
        assertOperation(FIND, 2, 0, 0);
        assertOperation(COUNT, 2, 0, 0);
    }

    @Test
    void comparesBsonArraysAndPreservesScalarTypes() throws InterruptedException {
        var values = List.of(EMAIL, 7, true);
        var filter = new Document("email", new Document("$in", values));
        var context = new SpringContextObject();
        Context.set(context);
        ServiceConfigStore.updateBlocking(true);

        context.setBody(Map.of("email", Map.of("$in", List.of(EMAIL, "7", true))));
        assertNotNull(collection.find(filter).first());
        assertEquals(0, AttackQueue.getSize());

        resetObservations();
        context.setBody(Map.of("email", Map.of("$in", values)));
        assertThrows(
                NoSQLInjectionException.class, () -> collection.find(filter).first());
        assertTrue(commands.isEmpty());
        assertEquals(1, AttackQueue.getSize());
        var event = assertInstanceOf(DetectedAttackEvent.class, AttackQueue.get());
        var payload = new Document("$in", values).toBsonDocument();
        assertEquals(payload, BsonDocument.parse(event.attack().payload()));
        assertOperation(FIND, 1, 1, 1);
    }

    @Test
    void bypassedRequestsAndApplicationAggregationAreNotScanned() {
        var context = new SpringContextObject();
        context.setBody(Map.of("email", OPERATORS));
        Context.set(context);
        ServiceConfigStore.updateBlocking(true);
        var filter = new Document("email", new Document("$eq", EMAIL));

        assertNotNull(
                collection.aggregate(List.of(new Document("$match", filter))).first());
        assertTrue(StatisticsStore.getStatsRecord().operations().values().stream()
                .noneMatch(record -> record.getKind() == OperationKind.NOSQL_OP));
        Context.markBypassed();
        assertNotNull(collection.find(filter).first());
        assertEquals(List.of("aggregate", "find"), commands);
        assertEquals(0, AttackQueue.getSize());
        assertOperation(FIND, 1, 0, 0);
    }

    @Test
    void paddingAndWideOperatorValuesDoNotDisableBlocking() {
        var context = new SpringContextObject();
        var body = new LinkedHashMap<String, Object>();
        body.put("pad", Collections.nCopies(6_000, 0));
        var operators = Map.of("$nin", Collections.nCopies(10_001, "unused"));
        body.put("email", operators);
        context.setBody(body);
        Context.set(context);
        ServiceConfigStore.updateBlocking(true);
        var filter = new Document("email", new Document(operators));

        assertThrows(
                NoSQLInjectionException.class, () -> collection.find(filter).first());
        assertTrue(commands.isEmpty());
        assertOperation(FIND, 1, 1, 1);
    }

    @Test
    void comparisonBudgetIsReportedAndHonorsBlockingMode() throws InterruptedException {
        var values = Collections.nCopies(260_000, 42);
        var operators = Map.of("$nin", values);
        var context = new SpringContextObject();
        context.setBody(Map.of("email", operators));
        Context.set(context);
        var filter = new Document("email", new Document(operators));

        ServiceConfigStore.updateBlocking(false);
        assertNotNull(collection.find(filter).first());
        assertEquals(List.of("find"), commands);
        assertOperation(FIND, 1, 1, 0);
        assertEquals(1, AttackQueue.getSize());
        var report =
                assertInstanceOf(DetectedAttackEvent.class, AttackQueue.get()).attack();
        assertEquals("comparison_limit_exceeded", report.metadata().get("reason"));

        resetObservations();
        ServiceConfigStore.updateBlocking(true);
        assertThrows(
                NoSQLInjectionException.class, () -> collection.find(filter).first());
        assertTrue(commands.isEmpty());
        assertOperation(FIND, 1, 1, 1);
    }

    @Test
    void scansThroughNestedLogicalFilters() {
        var context = new SpringContextObject();
        context.setBody(Map.of("email", OPERATORS));
        Context.set(context);
        ServiceConfigStore.updateBlocking(true);
        var leaf = new Document("email", new Document("$eq", EMAIL));
        var filter = leaf;
        for (int level = 0; level < 40; level++) {
            filter = new Document("$and", List.of(filter));
        }

        var nested = filter;
        assertThrows(
                NoSQLInjectionException.class, () -> collection.find(nested).first());
        assertTrue(commands.isEmpty());
    }

    private void assertMonitorAndBlock(Runnable read, String operation, String command) throws InterruptedException {
        ServiceConfigStore.updateBlocking(false);
        read.run();
        assertEquals(List.of(command), commands);
        assertFinding(operation, false);
        assertOperation(operation, 1, 1, 0);

        resetObservations();
        ServiceConfigStore.updateBlocking(true);
        assertThrows(NoSQLInjectionException.class, read::run);
        assertTrue(commands.isEmpty());
        assertFinding(operation, true);
        assertOperation(operation, 1, 1, 1);
    }

    private static void assertFinding(String operation, boolean blocked) throws InterruptedException {
        assertEquals(1, AttackQueue.getSize());
        var attack =
                assertInstanceOf(DetectedAttackEvent.class, AttackQueue.get()).attack();
        assertEquals("nosql_injection", attack.kind());
        assertEquals(operation, attack.operation());
        assertEquals("body", attack.source());
        assertEquals(".email", attack.path());
        assertEquals(new BsonDocument("$eq", new BsonString(EMAIL)), BsonDocument.parse(attack.payload()));
        assertEquals(blocked, attack.blocked());
    }

    private static void assertOperation(String operation, long total, int detected, int blocked) {
        var operations = StatisticsStore.getStatsRecord().operations();
        var record = operations.get(operation);
        assertNotNull(record);
        assertEquals(OperationKind.NOSQL_OP, record.getKind());
        assertEquals(total, record.total());
        assertEquals(Map.of("total", detected, "blocked", blocked), record.getAttacksDetected());
    }

    private void resetObservations() {
        commands.clear();
        AttackQueue.clear();
        StatisticsStore.clear();
    }

    @org.springframework.data.mongodb.core.mapping.Document(collection = COLLECTION)
    record User(String email) {}

    record ExistsController(MongoTemplate template) {
        @PostMapping
        public boolean exists(@RequestBody Map<String, Object> body) {
            return template.exists(Query.query(Criteria.where("email").is(body.get("email"))), User.class);
        }
    }

    record Email(String value) {}

    record LoginRequest(Object password) {}

    private static class EmailCodec implements Codec<Email> {
        @Override
        public void encode(BsonWriter writer, Email value, EncoderContext context) {
            writer.writeString(value.value());
        }

        @Override
        public Email decode(BsonReader reader, DecoderContext context) {
            return new Email(reader.readString());
        }

        @Override
        public Class<Email> getEncoderClass() {
            return Email.class;
        }
    }
}
