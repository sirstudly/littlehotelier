package com.macbackpackers.jobs;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.DiscriminatorValue;
import jakarta.persistence.Entity;
import jakarta.persistence.Transient;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;

import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.services.GmailService;
import com.macbackpackers.services.StayContactDigestService;
import com.macbackpackers.services.StayContactDigestService.CancelledRow;
import com.macbackpackers.services.StayContactDigestService.StayRow;

/**
 * Emails a plain-text digest of guests in-house on {@code stay_date}: new bookings (optionally only those made in the
 * last {@code booked_within_hours}) plus a cancelled block when any reservations were removed in the last 24 hours.
 * Sent every run, including when there is nothing new. Stops once today is after {@code stop_after_date}.
 */
@Entity
@DiscriminatorValue( value = "com.macbackpackers.jobs.SendStayContactDigestEmailJob" )
public class SendStayContactDigestEmailJob extends AbstractJob {

    @Autowired
    @Transient
    private StayContactDigestService digestService;

    @Autowired
    @Transient
    private GmailService gmailService;

    @Override
    public void processJob() throws Exception {
        LocalDate stayDate = getStayDate();
        LocalDate stopAfter = getStopAfterDate();
        if ( stopAfter != null && LocalDate.now().isAfter( stopAfter ) ) {
            LOGGER.info( "Stay contact digest for {} is past stop_after_date {}; not sending", stayDate, stopAfter );
            return;
        }

        List<String> to = getEmailList( "to_emails", true );
        List<String> cc = getEmailList( "cc_emails", false );
        List<String> columns = StayContactDigestService.parseColumns( getParameter( "columns" ) );
        Integer bookedWithinHours = getBookedWithinHours();

        List<StayRow> rows = digestService.fetchInHouse( stayDate, bookedWithinHours );
        List<CancelledRow> cancelled = getIncludeCancellations()
                ? digestService.fetchCancelled( stayDate )
                : new ArrayList<>();

        String subject = StringUtils.defaultIfBlank( getParameter( "subject" ),
                "Guest contact digest - in-house " + stayDate );
        String body = StayContactDigestService.buildBody( stayDate, bookedWithinHours, columns, rows, cancelled );
        gmailService.sendHtmlEmailToWithCc( to, cc, subject, body );
        LOGGER.info( "Stay contact digest for {}: {} new row(s), {} cancelled, sent to {}", stayDate, rows.size(),
                cancelled.size(), to );
    }

    public LocalDate getStayDate() {
        String raw = getParameter( "stay_date" );
        if ( StringUtils.isBlank( raw ) ) {
            throw new MissingUserDataException( "Missing or blank parameter stay_date" );
        }
        try {
            return LocalDate.parse( raw.trim() );
        }
        catch ( java.time.format.DateTimeParseException e ) {
            throw new MissingUserDataException( "Invalid stay_date (expected YYYY-MM-DD): " + raw );
        }
    }

    public LocalDate getStopAfterDate() {
        String raw = getParameter( "stop_after_date" );
        if ( StringUtils.isBlank( raw ) ) {
            return null;
        }
        try {
            return LocalDate.parse( raw.trim() );
        }
        catch ( java.time.format.DateTimeParseException e ) {
            throw new MissingUserDataException( "Invalid stop_after_date (expected YYYY-MM-DD): " + raw );
        }
    }

    public Integer getBookedWithinHours() {
        String raw = getParameter( "booked_within_hours" );
        if ( StringUtils.isBlank( raw ) ) {
            return null;
        }
        try {
            int hours = Integer.parseInt( raw.trim() );
            if ( hours > 0 ) {
                return hours;
            }
        }
        catch ( NumberFormatException e ) {
            // fall through to the exception below
        }
        throw new MissingUserDataException( "booked_within_hours must be a positive integer, got: " + raw );
    }

    public boolean getIncludeCancellations() {
        String raw = getParameter( "include_cancellations" );
        if ( StringUtils.isBlank( raw ) ) {
            return true;
        }
        if ( "true".equalsIgnoreCase( raw.trim() ) ) {
            return true;
        }
        if ( "false".equalsIgnoreCase( raw.trim() ) ) {
            return false;
        }
        throw new MissingUserDataException( "include_cancellations must be true or false, got: " + raw );
    }

    /**
     * @param name parameter name (comma-delimited addresses)
     * @param required whether the parameter must be present
     * @return addresses, each checked to be internal
     */
    public List<String> getEmailList( String name, boolean required ) {
        String raw = getParameter( name );
        if ( StringUtils.isBlank( raw ) ) {
            if ( required ) {
                throw new MissingUserDataException( "Missing or blank parameter " + name );
            }
            return new ArrayList<>();
        }
        List<String> emails = new ArrayList<>();
        for ( String part : raw.split( "," ) ) {
            String address = part.trim();
            if ( address.isEmpty() ) {
                continue;
            }
            if ( false == StayContactDigestService.isInternalAddress( address ) ) {
                throw new MissingUserDataException( name + " must be internal (@macbackpackers.com or "
                        + "@macbackpackerstours.com): " + address );
            }
            emails.add( address );
        }
        if ( required && emails.isEmpty() ) {
            throw new MissingUserDataException( "Missing or blank parameter " + name );
        }
        return emails;
    }
}
