package dev.conveyor.internal.job.usecases.getjob;

import dev.conveyor.apps.api.ApiApplication;
import dev.conveyor.apps.queue.RunningQueue;
import dev.conveyor.internal.api.rest.jobs.GetJobController;
import dev.conveyor.internal.job.domain.Job;
import dev.conveyor.internal.job.domain.JobId;
import dev.conveyor.internal.job.infra.InMemoryJobStore;
import dev.conveyor.internal.job.usecases.StoreError.Unavailable;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.InvalidJobId;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.NotFound;
import dev.conveyor.internal.job.usecases.getjob.GetJobError.StoreUnavailable;
import dev.conveyor.pkg.Result;
import dev.conveyor.pkg.Result.Err;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Every test for "read a job", in one place:
 * <ul>
 *   <li>{@link Logic}: what GetJob decides. The store is mocked.</li>
 *   <li>{@link Parse}: which ids are well formed.</li>
 *   <li>{@link Store}: the real in-memory store returns what was saved.</li>
 *   <li>{@link Http}: {@code GET /jobs/{id}}, HTTP in and out. GetJob is mocked.</li>
 *   <li>{@link EndToEnd}: the real api role, nothing mocked: submit a job, then read it back.
 *       Proves submit and read share one store, which no mocked test can.</li>
 * </ul>
 */
class GetJobTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");
    private static final JobId ID = new JobId("s0-g1-7");

    private static Job demoJob() {
        return Job.queued(ID, "demo", Optional.of("order-1"), "payments", "charge_card",
                "{\"amount\":50}", 5, NOW);
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @ExtendWith(MockitoExtension.class)
    class Logic {

        @Mock
        private GetJobStore store;

        @InjectMocks
        private GetJob getJob;

        @Test
        void returnsTheJob() {
            when(store.get(ID)).thenReturn(Result.ok(Optional.of(demoJob())));

            assertThat(getJob.get(new GetJobQuery("demo", "s0-g1-7")))
                    .isEqualTo(Result.ok(demoJob()));
        }

        @Test
        void unknownJobIsNotFound() {
            when(store.get(ID)).thenReturn(Result.ok(Optional.empty()));

            assertThat(getJob.get(new GetJobQuery("demo", "s0-g1-7")))
                    .isEqualTo(Result.err(new NotFound(ID)));
        }

        // Same answer as "doesn't exist": a 403 here would confirm the id is real.
        @Test
        void anotherAccountsJobIsNotFound() {
            when(store.get(ID)).thenReturn(Result.ok(Optional.of(demoJob())));

            assertThat(getJob.get(new GetJobQuery("someone-else", "s0-g1-7")))
                    .isEqualTo(Result.err(new NotFound(ID)));
        }

        // Garbage never reaches the store: no wasted lookup, and no odd keys in a real shard.
        @Test
        void malformedIdIsRejectedWithoutAskingTheStore() {
            assertThat(getJob.get(new GetJobQuery("demo", "abc")))
                    .isInstanceOf(Err.class)
                    .extracting(result -> ((Err<Job, GetJobError>) result).error())
                    .isInstanceOf(InvalidJobId.class);

            verifyNoInteractions(store);
        }

        @Test
        void storeFailureIsStoreUnavailable() {
            when(store.get(ID)).thenReturn(Result.err(new Unavailable("disk read failed")));

            assertThat(getJob.get(new GetJobQuery("demo", "s0-g1-7")))
                    .isEqualTo(Result.err(new StoreUnavailable("disk read failed")));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Parse {

        @ParameterizedTest
        @ValueSource(strings = {"s0-g1-7", "s12-g3-40000"})
        void acceptsWellFormedIds(String text) {
            assertThat(JobId.parse(text)).contains(new JobId(text));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "",            // nothing
                "abc",         // not an id at all
                "s0-7",        // generation missing
                "s-g1-7",      // shard number missing
                "s0-g1-",      // sequence missing
                "s0-g1-x",     // sequence not a number
                "S0-G1-7",     // ids are lower case; we never hand out upper case
                "s-1-g1-7",    // negative shard
                "s0-g1--7",    // negative sequence
                "s0-g1-7 ",    // trailing space
        })
        void rejectsMalformedIds(String text) {
            assertThat(JobId.parse(text)).isEmpty();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    class Store {

        private final InMemoryJobStore store = new InMemoryJobStore(0, 1);

        @Test
        void returnsASavedJob() {
            Job job = demoJob();
            store.insert(job);

            assertThat(store.get(ID)).isEqualTo(Result.ok(Optional.of(job)));
        }

        @Test
        void unknownIdIsEmptyNotAnError() {
            assertThat(store.get(new JobId("s0-g1-999"))).isEqualTo(Result.ok(Optional.empty()));
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @WebMvcTest(GetJobController.class)
    class Http {

        /** Same reason as in SubmitJobTest: points the web test at the REST handlers only. */
        @SpringBootApplication(scanBasePackages = {"dev.conveyor.internal.api.rest.common", "dev.conveyor.internal.api.rest.jobs"})
        static class WebLayer {
        }

        @Autowired
        private MockMvcTester mvc;

        @MockitoBean
        private GetJob getJob;

        // Exact fields, nothing extra. The payload is left out on purpose: it can be big and
        // may hold the customer's sensitive data; a status check doesn't need it.
        @Test
        void foundReplies200WithTheJob() {
            when(getJob.get(any())).thenReturn(Result.ok(demoJob()));

            assertThat(get("/jobs/s0-g1-7"))
                    .hasStatus(200)
                    .bodyJson().isStrictlyEqualTo("""
                            {
                              "job_id": "s0-g1-7",
                              "function": "payments",
                              "type": "charge_card",
                              "status": "QUEUED",
                              "attempts": 0,
                              "max_attempts": 5,
                              "run": 1,
                              "created_at": "2026-12-30T10:00:00Z"
                            }""");
        }

        // The controller adds the account and passes the raw id through unchecked.
        @Test
        void asksForTheIdInTheUrlAsTheDemoAccount() {
            when(getJob.get(any())).thenReturn(Result.ok(demoJob()));

            assertThat(get("/jobs/s0-g1-7")).hasStatus(200);

            verify(getJob).get(new GetJobQuery("demo", "s0-g1-7"));
        }

        // Checks the exact message and that GetJob was called. Spring's own 404 for a
        // missing route would also be a 404, so the status alone proves nothing.
        @Test
        void notFoundReplies404() {
            when(getJob.get(any())).thenReturn(Result.err(new NotFound(new JobId("s0-g1-999"))));

            assertThat(get("/jobs/s0-g1-999"))
                    .hasStatus(404)
                    .bodyJson().isStrictlyEqualTo("""
                            {"error": "not_found", "message": "job s0-g1-999 not found"}""");
            verify(getJob).get(new GetJobQuery("demo", "s0-g1-999"));
        }

        @Test
        void malformedIdReplies400() {
            when(getJob.get(any())).thenReturn(Result.err(new InvalidJobId("bad id")));

            assertThat(get("/jobs/abc"))
                    .hasStatus(400)
                    .bodyJson().extractingPath("$.error").isEqualTo("invalid_job_id");
        }

        @Test
        void storeUnavailableReplies503WithRetryAfter() {
            when(getJob.get(any())).thenReturn(Result.err(new StoreUnavailable("disk read failed")));

            MvcTestResult result = get("/jobs/s0-g1-7");

            assertThat(result)
                    .hasStatus(503)
                    .hasHeader("Retry-After", "1")
                    .bodyJson().extractingPath("$.error").isEqualTo("store_unavailable");
            // Our internals stay in our logs.
            assertThat(result).bodyText().doesNotContain("disk read failed");
        }

        private MvcTestResult get(String path) {
            return mvc.get().uri(path).exchange();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────
    @Nested
    @SpringBootTest(classes = ApiApplication.class)
    @AutoConfigureMockMvc
    class EndToEnd {

        // A real queue behind the api: the job goes api → queue on submit and back on read.
        @DynamicPropertySource
        static void queue(DynamicPropertyRegistry registry) {
            registry.add("queue.url", RunningQueue::url);
        }

        @Autowired
        private MockMvcTester mvc;

        @Test
        void aSubmittedJobCanBeReadBack() {
            MvcTestResult submitted = mvc.post().uri("/jobs")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"function":"payments","type":"charge_card","payload":{"amount":50}}""")
                    .exchange();
            assertThat(submitted).hasStatus(202);
            String location = submitted.getResponse().getHeader("Location");

            // Follow the Location header exactly as a customer would.
            assertThat(mvc.get().uri(location).exchange())
                    .hasStatus(200)
                    .bodyJson().isLenientlyEqualTo("""
                            {"job_id": "%s", "function": "payments", "type": "charge_card",
                             "status": "QUEUED", "attempts": 0, "run": 1}"""
                            .formatted(location.substring("/jobs/".length())));
        }

        // Exact message, not just the status: with no GET route at all, Spring's own 404
        // also comes out as "not_found" through ApiErrorHandler, and would pass a looser check.
        @Test
        void aJobThatWasNeverCreatedIs404() {
            assertThat(mvc.get().uri("/jobs/s0-g1-999999").exchange())
                    .hasStatus(404)
                    .bodyJson().isStrictlyEqualTo("""
                            {"error": "not_found", "message": "job s0-g1-999999 not found"}""");
        }
    }
}
