
package com.macbackpackers.dao;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import jakarta.persistence.NoResultException;

import com.macbackpackers.beans.AirbnbImportBatch;
import com.macbackpackers.beans.AirbnbPayment;
import com.macbackpackers.beans.AirbnbPayoutEmailLine;
import com.macbackpackers.services.AirbnbPayoutEmailParser;
import com.macbackpackers.beans.BlacklistEntry;
import com.macbackpackers.beans.BookingAssignment;
import com.macbackpackers.beans.BookingReport;
import com.macbackpackers.beans.BookingSourceLookup;
import com.macbackpackers.beans.ConsecutiveBookingPair;
import com.macbackpackers.beans.GuestCommentReportEntry;
import com.macbackpackers.beans.HostelworldBooking;
import com.macbackpackers.beans.HousekeepingBed;
import com.macbackpackers.beans.Job;
import com.macbackpackers.beans.OccupancyVersion;
import com.macbackpackers.beans.JobScheduler;
import com.macbackpackers.beans.JobStatus;
import com.macbackpackers.beans.MostlyFullDormReportEntry;
import com.macbackpackers.beans.RoomBed;
import com.macbackpackers.beans.RoomBedLookup;
import com.macbackpackers.beans.ScheduledJob;
import com.macbackpackers.beans.SendEmailEntry;
import com.macbackpackers.beans.StripeRefund;
import com.macbackpackers.beans.StripeTransaction;
import com.macbackpackers.beans.UnpaidDepositReportEntry;
import org.apache.commons.lang3.time.FastDateFormat;
import org.springframework.dao.EmptyResultDataAccessException;

import com.macbackpackers.exceptions.IncorrectNumberOfRecordsUpdatedException;
import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.jobs.AbstractJob;
import com.macbackpackers.jobs.CalculateEdinburghVisitorLevyForBookingJob;
import com.macbackpackers.jobs.ResetCloudbedsSessionJob;

public interface WordPressDAO {

    /**
     * Returns whether the property manager is Cloudbeds.
     * 
     * @return true if cloudbeds, false if not.
     */
    boolean isCloudbeds();

    /**
     * Format for use when parsing whole dates (e.g. checkin/checkout dates, etc.)
     */
    FastDateFormat DATE_FORMAT_YYYY_MM_DD = FastDateFormat.getInstance( "yyyy-MM-dd 00:00:00" );

    /**
     * Insert booking report records.
     * 
     * @param bookingReport records to insert
     */
    void insertBookingReport( List<BookingReport> bookingReport );

    /**
     * Delete booking report records by jobId.
     * 
     * @param jobId job id
     */
    void deleteBookingReport( int jobId );

    /**
     * Inserts a job and associated parameters
     * 
     * @param job job to insert
     * @return PK of job
     */
    int insertJob( Job job );

    /** Minimum hours between non-refundable charge attempts for the same reservation. */
    int NON_REFUNDABLE_CHARGE_COOLDOWN_HOURS = 23;

    /**
     * Returns true if a {@code ChargeNonRefundableBookingJob} for the given reservation should not
     * be enqueued: either one is still pending, or any attempt was recorded within
     * {@link #NON_REFUNDABLE_CHARGE_COOLDOWN_HOURS} hours.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasChargeNonRefundableJobForReservation( String reservationId );

    /**
     * Returns true if a recent {@code ChargeNonRefundableBookingJob} exists for the reservation,
     * using the same rules as {@link #hasChargeNonRefundableJobForReservation(String)} but with a
     * configurable cooldown and an optional job id to exclude (the job currently executing).
     *
     * @param reservationId Cloudbeds reservation id
     * @param hoursBack cooldown window in hours
     * @param excludeJobId job id to ignore, or null when checking before enqueue
     */
    boolean hasRecentChargeNonRefundableJobForReservation( String reservationId, int hoursBack, Integer excludeJobId );

    /**
     * Returns true if a recent {@code SendGmailJob} with the given subject already exists:
     * either one is still pending, or any attempt was recorded within {@code hoursBack} hours.
     *
     * @param subject email subject parameter value
     * @param hoursBack cooldown window in hours
     */
    boolean hasRecentSendGmailJobWithSubject( String subject, int hoursBack );

    /**
     * Returns true if a pending {@code CalculateEdinburghVisitorLevyForBookingJob} already exists
     * for the given reservation.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasCalculateEdinburghVisitorLevyJobForReservation( String reservationId );

    /**
     * True if a pending {@code VoidAirbnbServiceFeeOnCancelJob} exists for the reservation
     * (status {@code submitted}, {@code processing}, or {@code retry}).
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasPendingVoidAirbnbServiceFeeOnCancelJobForReservation( String reservationId );

    /**
     * Minimum hours between Hostelworld Pay Now / Airbnb prepaid payment job attempts for the
     * same reservation (enqueue + execution cooldown).
     */
    int CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS = 24;

    /**
     * True if a pending {@code HostelworldPayNowPaymentJob} exists for the reservation
     * (status {@code submitted}, {@code processing}, or {@code retry}).
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasPendingHostelworldPayNowPaymentJobForReservation( String reservationId );

    /**
     * True if a {@code HostelworldPayNowPaymentJob} for the reservation has already completed
     * successfully (used by the WebSocket listener to avoid re-enqueueing after a successful run).
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasCompletedHostelworldPayNowPaymentJobForReservation( String reservationId );

    /**
     * Enqueue gate: pending Pay Now job, or any completed/failed attempt within
     * {@link #CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS}.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasHostelworldPayNowPaymentJobForReservation( String reservationId );

    /**
     * Recent {@code HostelworldPayNowPaymentJob} for the reservation (same rules as
     * {@link #hasRecentChargeNonRefundableJobForReservation}).
     *
     * @param reservationId Cloudbeds reservation id
     * @param hoursBack cooldown window in hours
     * @param excludeJobId job id to ignore, or null when checking before enqueue
     */
    boolean hasRecentHostelworldPayNowPaymentJobForReservation( String reservationId, int hoursBack,
            Integer excludeJobId );

    /**
     * True if a pending {@code CreateHostelworldPayNowPaymentJob} exists (any params).
     * Used to coalesce orphan NonAssigned-delete reconciles.
     */
    boolean hasPendingCreateHostelworldPayNowPaymentJob();

    /**
     * True if a pending {@code AirbnbPrepaidPaymentJob} exists for the reservation.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasPendingAirbnbPrepaidPaymentJobForReservation( String reservationId );

    /**
     * True if an {@code AirbnbPrepaidPaymentJob} for the reservation has already completed.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasCompletedAirbnbPrepaidPaymentJobForReservation( String reservationId );

    /**
     * Enqueue gate: pending Airbnb prepaid job, or any completed/failed attempt within
     * {@link #CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS}.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasAirbnbPrepaidPaymentJobForReservation( String reservationId );

    /**
     * Recent {@code AirbnbPrepaidPaymentJob} for the reservation (same rules as
     * {@link #hasRecentChargeNonRefundableJobForReservation}).
     *
     * @param reservationId Cloudbeds reservation id
     * @param hoursBack cooldown window in hours
     * @param excludeJobId job id to ignore, or null when checking before enqueue
     */
    boolean hasRecentAirbnbPrepaidPaymentJobForReservation( String reservationId, int hoursBack,
            Integer excludeJobId );

    /**
     * True if a pending {@code CreateAirbnbPrepaidPaymentJob} exists (any params).
     * Used to coalesce orphan NonAssigned-delete reconciles.
     */
    boolean hasPendingCreateAirbnbPrepaidPaymentJob();

    /**
     * Enqueue gate: pending {@code PrepaidChargeJob}, or any completed/failed attempt within
     * {@link #CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS}.
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasPrepaidChargeJobForReservation( String reservationId );

    /**
     * Recent {@code PrepaidChargeJob} for the reservation (same rules as
     * {@link #hasRecentChargeNonRefundableJobForReservation}).
     *
     * @param reservationId Cloudbeds reservation id
     * @param hoursBack cooldown window in hours
     * @param excludeJobId job id to ignore, or null when checking before enqueue
     */
    boolean hasRecentPrepaidChargeJobForReservation( String reservationId, int hoursBack,
            Integer excludeJobId );

    /**
     * True if a pending {@code CreatePrepaidChargeJob} exists (any params).
     * Used to coalesce orphan NonAssigned-delete reconciles.
     */
    boolean hasPendingCreatePrepaidChargeJob();

    /**
     * True when {@code hbo_airbnb_post_payment_field} is {@code gross_earnings}.
     * Auto {@code AirbnbPrepaidPaymentJob} posts {@code balanceDue − EVL} (≈gross); when the option
     * is {@code amount} (WordPress default), skip auto prepaid and wait for CSV import.
     */
    boolean isAirbnbPostPaymentFieldGrossEarnings();

    /**
     * True if a pending {@code BookingAssignmentEnrichJob} exists for the reservation
     * (status {@code submitted}, {@code processing}, or {@code retry}).
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasBookingAssignmentEnrichJobForReservation( String reservationId );

    /**
     * Returns a pending {@code CalculateEdinburghVisitorLevyForBookingJob} for the reservation
     * (status {@code submitted}, {@code processing}, or {@code retry}), or {@code null} if none.
     * When more than one pending job exists, returns the earliest by job id.
     *
     * @param reservationId Cloudbeds reservation id
     */
    CalculateEdinburghVisitorLevyForBookingJob findPendingCalculateEdinburghVisitorLevyJobForReservation(
            String reservationId );

    /**
     * Returns true if a pending {@code ArchiveAllTransactionNotesJob} already exists for the given
     * reservation (status {@code submitted}, {@code processing}, or {@code retry}).
     *
     * @param reservationId Cloudbeds reservation id
     */
    boolean hasArchiveAllTransactionNotesJobForReservation( String reservationId );

    /**
     * Returns jobs that reference the given Cloudbeds reservation id (or optionally a txn id)
     * via {@code wp_lh_job_param}, newest first.
     *
     * @param reservationId Cloudbeds reservation id
     * @param limit max rows (capped by caller)
     * @return non-null list of job summaries with parameters
     */
    List<Map<String, Object>> listJobsForReservation( String reservationId, int limit );

    /**
     * Returns the number of jobs at 'submitted' or 'processing'.
     * 
     * @return number of jobs
     */
    long getOutstandingJobCount();

    /**
     * Returns the number of jobs currently at 'processing'.
     *
     * @return number of jobs actively running
     */
    long getProcessingJobCount();

    /**
     * Updates the status of the given job.
     * 
     * @param jobId PK of job
     * @param status status to set
     * @param prevStatus the previous status to verify
     * @throws IncorrectNumberOfRecordsUpdatedException if job doesn't match prevStatus
     */
    void updateJobStatus( int jobId, JobStatus status, JobStatus prevStatus )
            throws IncorrectNumberOfRecordsUpdatedException;

    /**
     * Updates the status of the given job.
     * 
     * @param jobId PK of job
     * @param status status to set
     * @throws EmptyResultDataAccessException if record not found
     */
    void updateJobStatus( int jobId, JobStatus status ) throws EmptyResultDataAccessException;

    /**
     * Updates the status of the given job to {@code retry}, or {@code failed} when
     * {@code retry_count_remaining} is exhausted (defaults to 5 requeues).
     *
     * @param jobId PK of job
     * @return true if status set to retry, false if marked failed
     */
    boolean updateJobStatusToRetry( int jobId );

    /**
     * Updates the given job from 'submitted' to 'processing' and sets the jobStartDate and
     * jobEndDate. If the job is already at processing and the "processedBy" field matches this
     * processor, then this is also included and the fields updated. This method can be used to
     * "lock" a record for processing so another processor doesn't take it.
     * 
     * @param jobId the unique id of the job to update
     * @return true if we managed to update the row; false if the job wasn't found or wasn't in the
     *         correct state (if another processor had picked it up for example).
     */
    boolean updateJobStatusToProcessing( int jobId );

    /**
     * Updates all job statuses of 'processing' to 'failed'.
     */
    void resetAllProcessingJobsToFailed();

    /**
     * Updates all job statuses of 'processing' to 'submitted' for this processorId.
     */
    void resetAllProcessingJobsToSubmitted();

    /**
     * Returns the first job with a state of 'submitted' and by virtue of having selecting it, sets
     * the status to 'processing'. Additional side effect: when picking up the next job to process;
     * if it is dependent on another job at failed/aborted, it will set the status of this job to
     * aborted.
     * 
     * @return next job to run or null if no jobs to run
     */
    AbstractJob getNextJobToProcess();

    /**
     * Retrieve a job by PK.
     * 
     * @param id job ID
     * @return non-null job
     * @throws EmptyResultDataAccessException if job not found
     */
    AbstractJob fetchJobById( int id ) throws EmptyResultDataAccessException;

    /**
     * Retrieve a job by PK.
     *
     * @param id job ID
     * @param clazz expected class
     * @return non-null job
     * @throws EmptyResultDataAccessException if job not found
     */
    <T extends AbstractJob> T fetchJobById( int id, Class<T> clazz) throws EmptyResultDataAccessException;

    /**
     * Finds any outstanding {@link ResetCloudbedsSessionJob}s and returns the first one.
     * 
     * @return first ResetCloudbedsSessionJob if any
     */
    Optional<ResetCloudbedsSessionJob> fetchResetCloudbedsSessionJob();

    /**
     * Returns a list of active scheduled job definitions.
     * 
     * @return non-null list of jobs
     */
    List<ScheduledJob> fetchActiveScheduledJobs();

    /**
     * Retrieve a scheduled job by PK.
     * 
     * @param jobId job ID
     * @return non-null job
     * @throws EmptyResultDataAccessException if job not found
     */
    ScheduledJob fetchScheduledJobById( int jobId ) throws EmptyResultDataAccessException;

    /**
     * Updates the last scheduled date for the given scheduled job.
     * 
     * @param jobId ID of scheduled job to update
     * @throws EmptyResultDataAccessException if jobId doesn't exist
     */
    void updateScheduledJob( int jobId ) throws EmptyResultDataAccessException;

    /**
     * Returns the list of active job schedules.
     * 
     * @return non-null list of job schedules
     */
    List<JobScheduler> fetchActiveJobSchedules();
    
    /**
     * Updates an existing JobScheduler.
     * 
     * @param schedule job scheduler to save
     */
    void updateJobScheduler( JobScheduler schedule );

    /**
     * Checks whether the given job is at {@link JobStatus#processing} or
     * {@link JobStatus#submitted}.
     * 
     * @param classname fully qualified name of job class
     * @return true if job is currently running or submitted
     */
    boolean isJobCurrentlyPending( String classname );

    /**
     * Returns the most recent job of the given type.
     * 
     * @param jobType type of job
     * @return last job or null if not found
     */
    <T extends AbstractJob> T getLastJobOfType( Class<T> jobType );

    /**
     * Returns the most recent completed job of the given type.
     * 
     * @param jobType type of job
     * @return last job or null if not found
     */
    <T extends AbstractJob> T getLastCompletedJobOfType( Class<T> jobType );

    /**
     * Retrieves all reservation IDs used for all DepositChargeJobs between the given job IDs (Issue
     * with accidentally charging incorrect bookings - need to send retraction email).
     * 
     * @param jobIdStart job id inclusive
     * @param jobIdEnd job id inclusive
     * @return non-null list
     */
    List<String> getReservationIdsForDepositChargeJobs( int jobIdStart, int jobIdEnd );

    /**
     * Removes records older than the given date. Also clears guest details on
     * {@code wp_lh_booking_assignment} rows checked out more than 2 weeks ago.
     * 
     * @param specifiedDate records older than this will be removed.
     */
    void purgeRecordsOlderThan( Date specifiedDate );

    /**
     * Creates a report that determines reservations which, for the same room type, are split
     * amongst different rooms, and the consecutive bookings report (same guest, back-to-back
     * bookings in different rooms of the same room type).
     * 
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     */
    void runSplitRoomsReservationsReport( int allocationScraperJobId );

    /**
     * Pairs on the consecutive bookings report for {@code allocationScraperJobId} where the second booking checks in
     * today or later.
     */
    List<ConsecutiveBookingPair> fetchConsecutiveBookingPairsForShuffleHints( int allocationScraperJobId );

    /**
     * Stores a bed shuffle hint on the consecutive bookings report row(s) of the pair.
     *
     * @return rows updated
     */
    int updateConsecutiveBookingShuffleHint( int allocationScraperJobId, long reservationId, long nextReservationId,
            String status, String hint );

    /**
     * Reservations on the split room report for {@code allocationScraperJobId} with a row checking in today or later.
     * Deliberately no booking-level status filter: an in-house booking can still have beds that haven't arrived.
     */
    List<Long> fetchSplitRoomReservationIdsForShuffleHints( int allocationScraperJobId );

    /**
     * Stores a bed shuffle hint on every split room report row of the reservation.
     *
     * @return rows updated
     */
    int updateSplitRoomShuffleHint( int allocationScraperJobId, long reservationId, String status, String hint );

    /**
     * True unless a split room report for a later allocation scraper job has completed.
     */
    boolean isLatestSplitRoomReport( int allocationScraperJobId );

    /**
     * Creates a report with all bookings where no deposit had been paid yet.
     * 
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     */
    void runUnpaidDepositReport( int allocationScraperJobId );
    
    /**
     * Returns the last completed unpaid deposit report.
     * 
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     * @return unpaid deposit report or null if never run successfully
     */
    List<UnpaidDepositReportEntry> fetchUnpaidDepositReport( int allocationScraperJobId );

    /**
     * Returns true if the Hostelworld booking is exempt from automated cancellation.
     *
     * @param bookingReference Hostelworld booking reference (Cloudbeds third-party id)
     * @return true if present in {@code wp_hwl_cancel_booking_exempt}
     */
    boolean isHostelworldCancelBookingExempt( String bookingReference );

    /**
     * Returns the mostly-full dorm report rows for the given allocation scraper job.
     *
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     * @return mostly-full dorm report entries
     */
    List<MostlyFullDormReportEntry> fetchMostlyFullDormReport( int allocationScraperJobId );

    /**
     * Fetch reservation ids of current guest booking assignments (checking out on or after
     * yesterday) matching any entries in the given blacklist by name or email.
     *
     * @param blacklistEntries non-null list of blacklist entries to match
     * @return non-null list of distinct matching reservation ids
     */
    List<Long> fetchReservationIdsMatchingBlacklist( List<BlacklistEntry> blacklistEntries );

    /**
     * Returns a single guest comment by reservation ID.
     * 
     * @param reservationId ID of reservation
     * @return non-null guest comment report entry
     * @throws NoResultException if no results found
     */
    GuestCommentReportEntry fetchGuestComments( int reservationId ) throws NoResultException;

    /**
     * Creates a report with all bookings with more than 5 guests.
     * 
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     */
    void runGroupBookingsReport( int allocationScraperJobId );

    /**
     * Creates a report with guest dorm bookings where guest count is one less than room capacity.
     *
     * @param allocationScraperJobId job ID of the allocation scraper job to use data from
     */
    void runMostlyFullDormReport( int allocationScraperJobId );

    /**
     * Replaces the bed count report rows for the given date from the current booking assignments.
     * @param bedCountJobId job ID of the bed count job that refreshed the booking assignments (for logging)
     * @param selectionDate the report date in which to run for
     */
    void runBedCountsReport( int bedCountJobId, LocalDate selectionDate );

    /**
     * Returns the distinct {@code room_id}s of current booking assignments staying within the given
     * window that have no {@code wp_lh_rooms} row (e.g. a room moved to a new Cloudbeds room type).
     *
     * @param fromDate first stay date (inclusive)
     * @param toDate last stay date (inclusive)
     * @return non-null list of unmapped room ids
     */
    List<String> fetchUnmappedBookingAssignmentRoomIds( LocalDate fromDate, LocalDate toDate );

    /**
     * Inserts a new HW booking.
     * 
     * @param booking booking to save
     */
    void insertHostelworldBooking( HostelworldBooking booking );

    /**
     * Deletes all HW bookings matching the given arrival date.
     * 
     * @param checkinDate date of arrival
     */
    void deleteHostelworldBookingsWithArrivalDate( Date checkinDate );

    /**
     * Deletes all HW bookings matching the given booked date.
     * 
     * @param bookedDate date of booking
     */
    void deleteHostelworldBookingsWithBookedDate( Date bookedDate );

    /**
     * Deletes all HB bookings matching the given arrival date.
     * 
     * @param checkinDate date of arrival
     */
    void deleteHostelbookersBookingsWithArrivalDate( Date checkinDate );

    /**
     * Returns the room type (id) for the given hostelworld room type label.
     * 
     * @param roomTypeLabel e.g. 12 Bed Female Dorm
     * @return room type ID (or null if cannot be determined)
     */
    Integer getRoomTypeIdForHostelworldLabel( String roomTypeLabel );

    /**
     * Returns all room type IDs available.
     * 
     * @return non-null list of room types
     */
    List<Integer> getAllRoomTypeIds();

    /**
     * Returns a map of all RoomBeds.
     * 
     * @return non-null map
     */
    Map<RoomBedLookup, RoomBed> fetchAllRoomBeds();

    /**
     * Replaces Cloudbeds bed mappings in wp_lh_rooms. Rows with {@code room = 'Unallocated'} are not removed.
     *
     * @param roomBeds full snapshot built from Cloudbeds (may be empty to clear non-Unallocated rows only)
     */
    void replaceAllRoomBeds( List<RoomBed> roomBeds );

    /**
     * Returns the ID of the last completed allocation scraper job.
     * 
     * @return job ID or null if none exist
     */
    Integer getLastCompletedAllocationScraperJobId();

    /**
     * Searches current guest rows in {@code wp_lh_booking_assignment} for distinct Cloudbeds
     * reservation ids matching a guest name (token LIKE) or exact {@code booking_reference} /
     * {@code reservation_id}, nearest check-in to today first. Guest names are nulled on
     * backfilled history, so names only match recent/future stays. Used by ronbot to avoid slow
     * Cloudbeds name search.
     *
     * @param query staff search string (name or ref); blank returns empty
     * @param maxResults max distinct reservation ids to return (must be &gt; 0)
     * @return non-null list of reservation id strings, empty if no matches
     */
    List<String> searchReservationIdsInBookingAssignments( String query, int maxResults );

    /**
     * Inserts/updates the table for guest comments with a block of guest comments.
     * {@code reservationId} and {@code comments} must be populated. Rows whose comments
     * text changed are marked for guest request re-extraction ({@code classified_date} nulled).
     * 
     * @param comments the guest comment (if applicable) for the reservation
     */
    void updateGuestCommentsForReservations( List<GuestCommentReportEntry> comments );

    /**
     * Returns guest comments still awaiting guest request extraction, limited to reservations
     * with a current guest booking assignment checking out on or after yesterday.
     *
     * @param maxResults maximum number of rows to return
     * @return non-null list ordered by reservation id
     */
    List<GuestCommentReportEntry> fetchUnclassifiedGuestComments( int maxResults );

    /**
     * Saves the extracted guest request and stamps {@code classified_date}. Clears
     * {@code acknowledged_date} when a previously saved (non-null) request is replaced by a different one.
     * Does nothing if the row has since been classified or its comments no longer match
     * {@code comments}, so a stale or duplicate extraction can't overwrite a newer one.
     *
     * @param reservationId reservation id
     * @param comments the comments text the request was extracted from
     * @param guestRequest actionable guest request, or null if nothing to action
     */
    void updateGuestRequest( int reservationId, String comments, String guestRequest );

    /**
     * Returns the wordpress option for the given property.
     * 
     * @param property name of key to get
     * @return option value or null if key doesn't exist
     */
    String getOption( String property );

    /**
     * Retrieves the default option based on the given property and default value.
     *
     * @param property the property key to search for the option
     * @param defaultValue the value to return if the property is not found
     * @return the option associated with the property key or the provided default value if the property is unavailable
     */
    String getDefaultOption(String property, String defaultValue);

    /**
     * Returns the wordpress option for the given property reading from the DB.
     *
     * @param property name of key to get
     * @return option value or null if key doesn't exist
     */
    String getOptionNoCache( String property );

    /**
     * Returns the Cloudbeds CSRF token from the current session.
     * 
     * @return CSRF token
     */
    String getCsrfToken();

    /**
     * Returns the wordpress option for the given property.
     * 
     * @param property name of key to get
     * @return non-null option value
     * @throws MissingUserDataException if property doesn't exist or is null
     */
    String getMandatoryOption( String property ) throws MissingUserDataException;

    /**
     * Returns the minimum number of people considered a group.
     *  
     * @return group booking size
     */
    int getGroupBookingSize();

    /**
     * Returns our 2Captcha API key.
     * 
     * @return API key (null if not found)
     */
    String get2CaptchaApiKey();

    /**
     * Returns true iff to send emails via Cloudbeds (rather than Gmail).
     * 
     * @return true to send email in cloudbeds, false otherwise.
     */
    boolean isCloudbedsEmailEnabled();

    /**
     * Sets the wordpress option for the given property.
     * 
     * @param property name of key to get
     * @param value value to set
     */
    void setOption( String property, String value );

    /**
     * Invalidates the options cache so that the next {@link #getOption(String)} (or related) call
     * will reload all options from the database.
     */
    void invalidateOptionsCache();

    /**
     * Sets the auth details on a stripe transaction.
     * 
     * @param id unique PK on wp_stripe_transaction
     * @param paymentStatus status on paymentIntent
     * @param authStatus outcome type
     * @param authStatusDetail outcome seller message
     * @param chargeId charge identifier
     * @param cardType e.g. amex, mastercard, visa
     * @param last4Digits last 4 digits of card used as payment
     */
    void updateStripeTransaction( int id, String paymentStatus, String authStatus, String authStatusDetail, String chargeId, String cardType, String last4Digits );

    /**
     * Reads a record from the stripe transaction table.
     * @param vendorTxCode primary key
     */
    StripeTransaction fetchStripeTransaction( String vendorTxCode );

    /**
     * Reads a record from the stripe refund table.
     * 
     * @param id primary key on stripe refund table
     * @return refund object to persist
     */
    StripeRefund fetchStripeRefund( int id );

    /**
     * Returns all stripe refunds at a particular status.
     * 
     * @return non-null list of refunds
     */
    List<StripeRefund> fetchStripeRefundsAtStatus( String status );

    /**
     * Updates the stripe refund table after attempting a refund.
     * 
     * @param id primary key on stripe refund table
     * @param chargeId stripe charge id being refunded
     * @param response stripe refund response (JSON)
     * @param status stripe status of refund
     */
    void updateStripeRefund( int id, String chargeId, String response, String status );

    /**
     * Inserts a record into the wp_booking_lookup_key table.
     * 
     * @param reservationId the unique cloudbeds reference
     * @param key the lookup key
     * @param paymentRequested (optional) payment amount
     */
    void insertBookingLookupKey( String reservationId, String key, BigDecimal paymentRequested );

    /**
     * Returns the most recently created lookup key for the reservation, if any.
     *
     * @param reservationId the unique cloudbeds reference
     * @return lookup key, or null if none exists
     */
    String findLatestBookingLookupKey( String reservationId );

    /**
     * Checks whether we've already sent an email (or are ready to send) an email to the
     * given address.
     * @param email address to send to
     * @return true if entry already exists, false otherwise
     */
    boolean doesSendEmailEntryExist( String email );
    
    /**
     * Creates the send email record specified.
     * 
     * @param record email record to save
     */
    void saveSendEmailEntry( SendEmailEntry record );

    /**
     * Deletes all send email records by email address.
     * 
     * @param emailAddress matched email address
     */
    void deleteSendEmailEntry( String emailAddress );

    /**
     * Returns all emails that haven't been sent yet.
     * @return list of unsent email entries
     */
    List<SendEmailEntry> fetchAllUnsentEmails();

    /**
     * Returns the email subject when sending emails to guests who have checked-out.
     * 
     * @return non-null email subject
     */
    String getGuestCheckoutEmailSubject();

    /**
     * Returns the email template when sending emails to guests who have checked-out.
     * 
     * @return non-null email template
     */
    String getGuestCheckoutEmailTemplate();

    /**
     * Returns the base URL for the payment portal.
     *
     * @return non-null URL
     */
    String getBookingPaymentsURL();

    /**
     * Returns the base URL for the bookings portal.
     * 
     * @return non-null URL
     */
    String getBookingsURL();

    // --- Realtime housekeeping occupancy (SCD2) ---

    /** Current occupancy versions ({@code valid_to IS NULL}). */
    List<OccupancyVersion> fetchCurrentOccupancy();

    /** Current occupancy for a single assignment key, or null. */
    OccupancyVersion fetchCurrentOccupancyByAssignmentKey( String assignmentKey );

    /** Current occupancy keyed by calendar event id, or null. */
    OccupancyVersion fetchCurrentOccupancyByCalendarEventId( String calendarEventId );

    /**
     * Closes the open version for {@code assignmentKey} (if any) and opens {@code next} as current.
     * No-op if {@code next} does not differ from the current version.
     *
     * @return true if a new version was written
     */
    boolean upsertOccupancyVersion( OccupancyVersion next );

    /** Closes the current version for the assignment (cancel / room_free). */
    void closeOccupancyVersion( String assignmentKey );

    /** Closes current version matched by calendar event id. */
    void closeOccupancyVersionByCalendarEventId( String calendarEventId );

    /**
     * Reconcile: desired currents replace existing currents. Closes assignments not in desired;
     * upserts each desired row.
     */
    void reconcileOccupancyCurrents( List<OccupancyVersion> desiredCurrents );

    /** Active rooms eligible for the housekeeping report (excludes Unallocated). */
    List<RoomBed> fetchActiveHousekeepingRooms();

    /** Replaces all rows in {@code wp_lh_housekeeping_bed}. */
    void replaceHousekeepingBeds( List<HousekeepingBed> beds );

    /** All current housekeeping bed projections. */
    List<HousekeepingBed> fetchHousekeepingBeds();

    // --- Booking assignment SCD2 (allocation reports) ---

    /** Current booking assignment versions ({@code valid_to IS NULL}). */
    List<BookingAssignment> fetchCurrentBookingAssignments();

    /** Current booking assignment versions with {@code checkout_date > date} (skips past stays). */
    List<BookingAssignment> fetchCurrentBookingAssignmentsCheckingOutAfter( LocalDate date );

    /** Distinct reservation ids present in any version (current or closed). */
    Set<Long> fetchBookingAssignmentReservationIds();

    /**
     * Inserts historical rows as-is (keeps {@code valid_from} / {@code valid_to}) using chunked
     * multi-row inserts, one transaction per chunk. Chunks never split a reservation; rows whose
     * reservation already exists at insert time are dropped.
     *
     * @return number of rows inserted
     */
    int insertBookingAssignments( List<BookingAssignment> rows );

    /** Current assignment for a single key, or null. */
    BookingAssignment fetchCurrentBookingAssignmentByKey( String assignmentKey );

    /** Current assignment keyed by calendar event id, or null. */
    BookingAssignment fetchCurrentBookingAssignmentByCalendarEventId( String calendarEventId );

    /**
     * Closes the open version for {@code assignmentKey} (if any) and opens {@code next} as current
     * when placement fields differ. Carries REST folio columns from the previous current onto {@code next}.
     *
     * @return true if a new version was written
     */
    boolean upsertBookingAssignment( BookingAssignment next );

    /** Closes the current version for the assignment (cancel / room_free). */
    void closeBookingAssignment( String assignmentKey );

    /** Closes current version matched by calendar event id. */
    void closeBookingAssignmentByCalendarEventId( String calendarEventId );

    /** Current guest versions for a reservation. */
    List<BookingAssignment> fetchCurrentBookingAssignmentsForReservation( long reservationId );

    /**
     * Closes all current guest versions for a reservation.
     *
     * @return number of rows closed
     */
    int closeBookingAssignmentsForReservation( long reservationId );

    /**
     * Closes all current guest versions for a Cloudbeds reservation identifier.
     *
     * @return number of rows closed
     */
    int closeBookingAssignmentsForReservationIdentifier( String reservationIdentifier );

    /**
     * Reconcile: desired currents replace existing currents within the snapshot window.
     * Currents missing from {@code desiredCurrents} are only closed when their stay overlaps
     * {@code [windowStart, windowEnd]} (rows outside the WS snapshot horizon are maintained by
     * live updates and heal). Null window bounds mean unbounded.
     */
    void reconcileBookingAssignmentCurrents( List<BookingAssignment> desiredCurrents,
            LocalDate windowStart, LocalDate windowEnd );

    /**
     * Overwrites the REST-owned folio columns on the current row in place from {@code folio}
     * (no new SCD2 version) and stamps {@code last_rest_fetched_at}.
     *
     * @return true if a current row was updated
     */
    boolean patchBookingAssignmentFolio( String assignmentKey, BookingAssignment folio );

    /**
     * Current guest assignments that have never been REST-enriched ({@code last_rest_fetched_at IS NULL}).
     */
    List<BookingAssignment> fetchBookingAssignmentsNeedingRestEnrich();

    /**
     * Distinct reservation ids among current guest assignments with null {@code last_rest_fetched_at}.
     */
    List<Long> fetchReservationIdsNeedingRestEnrich();

    /**
     * Booking sources with a commission divisor valid on {@code asOf}.
     */
    List<BookingSourceLookup> fetchCommissionRates( LocalDate asOf );

    // --- Airbnb payments import ---

    AirbnbImportBatch fetchAirbnbImportBatch( long batchId );

    void updateAirbnbImportBatch( AirbnbImportBatch batch );

    AirbnbPayment fetchAirbnbPaymentByConfirmationCode( String confirmationCode );

    AirbnbPayment fetchAirbnbPaymentByReservationId( String reservationId );

    /**
     * True if an import row for this reservation is processed or currently processing
     * (used to skip auto {@code AirbnbPrepaidPaymentJob}).
     */
    boolean hasActiveAirbnbPaymentImportForReservation( String reservationId );

    void upsertAirbnbPayment( AirbnbPayment payment );

    /**
     * Upsert from non-superseded payout-email lines for a confirmation code. Updates
     * amount/net/flags from email totals; never clears CSV {@code service_fee}/gross/dates.
     */
    void upsertAirbnbPaymentFromPayoutEmail( String confirmationCode );

    /**
     * Marks a cancel-notice email: create/update row as {@code needs_review} without inventing
     * cancellation-fee amounts.
     */
    void markAirbnbPaymentNeedsReviewFromCancelEmail( String confirmationCode, String subject );

    /**
     * Sets {@code paid_out_yn=Y} on the import row for the confirmation code (no-op if no row).
     * Sticky: never clears the flag.
     */
    void markAirbnbPaymentPaidOut( String confirmationCode );

    void updateAirbnbPayment( AirbnbPayment payment );

    /** True if this Gmail message id was already processed by the payout email poller. */
    boolean isAirbnbPayoutEmailProcessed( String gmailMessageId );

    /**
     * Persists a processed payout/cancel email and its line items. Returns the new email row id,
     * or {@code null} if the message id was already present (race).
     */
    Long insertAirbnbPayoutEmail( String gmailMessageId, String subject,
            List<AirbnbPayoutEmailLine> lines );

    /**
     * Non-superseded email remittance totals for a confirmation code (reservation sum, resolution
     * sum, guest). Returns null when no active email lines exist.
     */
    AirbnbPayoutEmailParser.EmailTotals fetchAirbnbPayoutEmailTotals( String confirmationCode );

    /**
     * Marks all payout-email lines for the confirmation code as superseded (CSV is now truth).
     */
    void supersedeAirbnbPayoutEmailLines( String confirmationCode );

    /**
     * True if a pending {@code AirbnbImportTransactionJob} exists for the confirmation code.
     */
    boolean hasPendingAirbnbImportTransactionJob( String confirmationCode );
}
