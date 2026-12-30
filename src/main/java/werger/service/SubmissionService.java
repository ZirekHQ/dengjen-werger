package werger.service;

import java.time.Clock;
import java.util.UUID;
import werger.adapters.db.SubmissionRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Submission;
import werger.domain.WorkItem;
import werger.ports.Result;

/** Turns a lease holder's translation into a submission awaiting review. */
public class SubmissionService {
    private final WorkItemRepo workItems;
    private final SubmissionRepo submissions;
    private final AccountGuard accounts;
    private final Clock clock;

    public SubmissionService(WorkItemRepo workItems, SubmissionRepo submissions, AccountGuard accounts, Clock clock) {
        this.workItems = workItems;
        this.submissions = submissions;
        this.accounts = accounts;
        this.clock = clock;
    }

    public Result<SubmitError, Submission> submit(WorkItem item, UUID submitter, String text) {
        Submission submission = new Submission(UUID.randomUUID(), item.id(), submitter, text, clock.instant());
        return accounts.save(submitter, new SubmitError.AccountDeleted(), () -> attempt(submission));
    }

    // The submission row must exist before the item can point at it, so a refused transition rolls the row back.
    private Result<SubmitError, Submission> attempt(Submission submission) {
        submissions.insert(submission);
        return workItems.moveToPendingReview(submission.workItem(), submission.submitter(), submission.id())
                ? Result.ok(submission)
                : Result.err(new SubmitError.NotLeaseHolder());
    }
}
