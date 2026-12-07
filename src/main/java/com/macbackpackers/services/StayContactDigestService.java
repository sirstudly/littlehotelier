package com.macbackpackers.services;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.springframework.stereotype.Service;

import com.macbackpackers.exceptions.MissingUserDataException;

/**
 * Builds the body of the stay contact digest: new bookings in-house on a given night (optionally only those booked in
 * the last N hours) plus, when there are any, reservations removed in the last 24 hours that were in-house that night.
 */
@Service
public class StayContactDigestService {

    public static final List<String> VALID_COLUMNS = List.of( "reservation_id", "guest_name", "email", "checkin_date",
            "checkout_date", "nights", "num_guests", "booking_source", "booking_reference", "booked_date",
            "rate_plan_name", "rooms", "payment_total", "payment_outstanding", "visitor_levy_total" );

    public static final String DEFAULT_COLUMNS = "reservation_id,email";

    public static final List<String> INTERNAL_DOMAINS = List.of( "macbackpackers.com", "macbackpackerstours.com" );

    public static final String NO_CONTACT = "(check Cloudbeds for phone/email)";

    /** Window used for the cancelled block. */
    public static final int CANCELLED_WINDOW_HOURS = 24;

    private static final DateTimeFormatter BOOKED_FORMAT = DateTimeFormatter.ofPattern( "yyyy-MM-dd HH:mm" );

    private static final String IN_HOUSE_SQL = "SELECT reservation_id, guest_name, email, checkin_date, checkout_date, "
            + "nights, num_guests, booking_source, booking_reference, booked_date, rate_plan_name, rooms, "
            + "payment_total, payment_outstanding, visitor_levy_total "
            + "FROM v_wp_lh_booking_reservation "
            + "WHERE checkin_date <= :stayDate AND checkout_date > :stayDate";

    private static final String CANCELLED_SQL = "SELECT r.reservation_id, "
            + "  (SELECT a.guest_name FROM wp_lh_booking_assignment a WHERE a.assignment_key = r.assignment_key "
            + "     ORDER BY a.valid_from DESC LIMIT 1) AS guest_name, "
            + "  (SELECT a.email FROM wp_lh_booking_assignment a WHERE a.assignment_key = r.assignment_key "
            + "     ORDER BY a.valid_from DESC LIMIT 1) AS email, "
            + "  r.checkin_date, r.checkout_date, r.removed_at "
            + "FROM v_wp_lh_booking_removed r "
            + "WHERE r.reservation_current_yn = 'N' "
            + "  AND r.removed_at >= NOW() - INTERVAL :hours HOUR "
            + "  AND r.checkin_date <= :stayDate AND r.checkout_date > :stayDate "
            + "ORDER BY r.checkin_date, r.reservation_id";

    public record StayRow( String reservationId, String guestName, String email, LocalDate checkin, LocalDate checkout,
            Integer nights, Integer numGuests, String bookingSource, String bookingReference, LocalDateTime bookedDate,
            String ratePlanName, String rooms, BigDecimal paymentTotal, BigDecimal paymentOutstanding,
            BigDecimal visitorLevyTotal ) {
    }

    public record CancelledRow( String reservationId, String guestName, String email, LocalDate checkin,
            LocalDate checkout, LocalDateTime removedAt ) {
    }

    @PersistenceContext
    private EntityManager em;

    /**
     * @param stayDate night that must fall within the stay (check-in on or before, check-out after)
     * @param bookedWithinHours only bookings made in the last N hours, or null for all
     */
    public List<StayRow> fetchInHouse( LocalDate stayDate, Integer bookedWithinHours ) {
        String sql = IN_HOUSE_SQL
                + ( bookedWithinHours != null ? " AND booked_date >= NOW() - INTERVAL :hours HOUR" : "" )
                + " ORDER BY checkin_date, reservation_id";
        jakarta.persistence.Query q = em.createNativeQuery( sql ).setParameter( "stayDate", stayDate );
        if ( bookedWithinHours != null ) {
            q.setParameter( "hours", bookedWithinHours );
        }
        List<StayRow> rows = new ArrayList<>();
        for ( Object o : q.getResultList() ) {
            rows.add( toStayRow( (Object[]) o ) );
        }
        return rows;
    }

    /** Reservations removed in the last {@link #CANCELLED_WINDOW_HOURS} hours that were in-house on the given night. */
    public List<CancelledRow> fetchCancelled( LocalDate stayDate ) {
        jakarta.persistence.Query q = em.createNativeQuery( CANCELLED_SQL )
                .setParameter( "hours", CANCELLED_WINDOW_HOURS )
                .setParameter( "stayDate", stayDate );
        List<CancelledRow> rows = new ArrayList<>();
        for ( Object o : q.getResultList() ) {
            Object[] c = (Object[]) o;
            rows.add( new CancelledRow( str( c[0] ), str( c[1] ), str( c[2] ), toDate( c[3] ), toDate( c[4] ),
                    toDateTime( c[5] ) ) );
        }
        return dedupeByReservation( rows );
    }

    /** The removed view has one row per bed; keep one row per reservation. */
    public static List<CancelledRow> dedupeByReservation( List<CancelledRow> rows ) {
        Map<String, CancelledRow> byId = new LinkedHashMap<>();
        for ( CancelledRow r : rows ) {
            byId.putIfAbsent( r.reservationId(), r );
        }
        return new ArrayList<>( byId.values() );
    }

    /**
     * @param raw comma-delimited column names; blank gives {@link #DEFAULT_COLUMNS}
     * @return validated, lower-case column names in the given order
     * @throws MissingUserDataException if any name is not a valid column
     */
    public static List<String> parseColumns( String raw ) {
        String text = StringUtils.defaultIfBlank( raw, DEFAULT_COLUMNS );
        List<String> columns = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for ( String part : text.split( "," ) ) {
            String name = part.trim().toLowerCase( Locale.ROOT );
            if ( name.isEmpty() ) {
                continue;
            }
            if ( VALID_COLUMNS.contains( name ) ) {
                columns.add( name );
            }
            else {
                unknown.add( name );
            }
        }
        if ( false == unknown.isEmpty() ) {
            throw new MissingUserDataException( "Unknown column(s) " + unknown + ". Valid: "
                    + String.join( ", ", VALID_COLUMNS ) );
        }
        if ( columns.isEmpty() ) {
            throw new MissingUserDataException( "No columns given. Valid: " + String.join( ", ", VALID_COLUMNS ) );
        }
        return columns;
    }

    /** True for an address at one of the internal domains (exact match, no subdomains). */
    public static boolean isInternalAddress( String address ) {
        if ( StringUtils.isBlank( address ) ) {
            return false;
        }
        String lower = address.trim().toLowerCase( Locale.ROOT );
        int at = lower.lastIndexOf( '@' );
        return at > 0 && INTERNAL_DOMAINS.contains( lower.substring( at + 1 ) );
    }

    /**
     * Builds the HTML body (plain text inside a {@code <pre>} block, because the Gmail sender sends HTML).
     *
     * @param cancelled cancelled rows; the cancelled block is left out when this is empty
     */
    public static String buildBody( LocalDate stayDate, Integer bookedWithinHours, List<String> columns,
            List<StayRow> rows, List<CancelledRow> cancelled ) {
        StringBuilder sb = new StringBuilder();
        sb.append( "Guest contact digest - in-house on the night of " ).append( stayDate ).append( '\n' );
        sb.append( "Format: " ).append( String.join( " | ", columns ) ).append( "\n\n" );

        if ( bookedWithinHours == null ) {
            sb.append( "All bookings in-house on this night:\n" );
            if ( rows.isEmpty() ) {
                sb.append( "No bookings found.\n" );
            }
        }
        else {
            sb.append( "New bookings in the last " ).append( bookedWithinHours ).append( "h:\n" );
            if ( rows.isEmpty() ) {
                sb.append( "No new bookings in the last " ).append( bookedWithinHours ).append( "h.\n" );
            }
        }
        for ( StayRow row : rows ) {
            sb.append( line( row, columns ) ).append( '\n' );
        }

        if ( cancelled != null && false == cancelled.isEmpty() ) {
            sb.append( "\nCancelled in the last " ).append( CANCELLED_WINDOW_HOURS ).append( "h (in-house " )
                    .append( stayDate ).append( "):\n" );
            sb.append( "Format: reservation_id | guest_name | email | checkin_date | checkout_date | removed_at\n" );
            for ( CancelledRow c : cancelled ) {
                sb.append( cancelledLine( c ) ).append( '\n' );
            }
        }
        return "<pre>" + StringEscapeUtils.escapeHtml4( sb.toString() ) + "</pre>";
    }

    static String line( StayRow row, List<String> columns ) {
        List<String> cells = new ArrayList<>();
        for ( String col : columns ) {
            cells.add( cell( row, col ) );
        }
        return String.join( " | ", cells );
    }

    static String cancelledLine( CancelledRow c ) {
        return String.join( " | ", Arrays.asList(
                orBlank( c.reservationId() ),
                orBlank( c.guestName() ),
                emailOrNote( c.email() ),
                c.checkin() == null ? "" : c.checkin().toString(),
                c.checkout() == null ? "" : c.checkout().toString(),
                c.removedAt() == null ? "" : c.removedAt().format( BOOKED_FORMAT ) ) );
    }

    static String cell( StayRow r, String col ) {
        return switch ( col ) {
            case "reservation_id" -> orBlank( r.reservationId() );
            case "guest_name" -> orBlank( r.guestName() );
            case "email" -> emailOrNote( r.email() );
            case "checkin_date" -> r.checkin() == null ? "" : r.checkin().toString();
            case "checkout_date" -> r.checkout() == null ? "" : r.checkout().toString();
            case "nights" -> r.nights() == null ? "" : String.valueOf( r.nights() );
            case "num_guests" -> r.numGuests() == null ? "" : String.valueOf( r.numGuests() );
            case "booking_source" -> orBlank( r.bookingSource() );
            case "booking_reference" -> orBlank( r.bookingReference() );
            case "booked_date" -> r.bookedDate() == null ? "" : r.bookedDate().format( BOOKED_FORMAT );
            case "rate_plan_name" -> orBlank( r.ratePlanName() );
            case "rooms" -> orBlank( r.rooms() );
            case "payment_total" -> money( r.paymentTotal() );
            case "payment_outstanding" -> money( r.paymentOutstanding() );
            case "visitor_levy_total" -> money( r.visitorLevyTotal() );
            default -> throw new IllegalArgumentException( "Unknown column " + col );
        };
    }

    static String money( BigDecimal value ) {
        return value == null ? "" : String.format( Locale.UK, "\u00a3%,.2f", value );
    }

    static String emailOrNote( String email ) {
        return StringUtils.isBlank( email ) || "N/A".equalsIgnoreCase( email.trim() ) ? NO_CONTACT : email.trim();
    }

    private static String orBlank( String value ) {
        return value == null ? "" : value;
    }

    private static StayRow toStayRow( Object[] c ) {
        return new StayRow( str( c[0] ), str( c[1] ), str( c[2] ), toDate( c[3] ), toDate( c[4] ), toInt( c[5] ),
                toInt( c[6] ), str( c[7] ), str( c[8] ), toDateTime( c[9] ), str( c[10] ), str( c[11] ),
                toMoney( c[12] ), toMoney( c[13] ), toMoney( c[14] ) );
    }

    private static String str( Object o ) {
        return o == null ? null : o.toString();
    }

    private static LocalDate toDate( Object o ) {
        if ( o == null ) {
            return null;
        }
        if ( o instanceof LocalDate ld ) {
            return ld;
        }
        if ( o instanceof java.sql.Date d ) {
            return d.toLocalDate();
        }
        return LocalDate.parse( o.toString().substring( 0, 10 ) );
    }

    private static LocalDateTime toDateTime( Object o ) {
        if ( o == null ) {
            return null;
        }
        if ( o instanceof LocalDateTime ldt ) {
            return ldt;
        }
        if ( o instanceof Timestamp ts ) {
            return ts.toLocalDateTime();
        }
        return LocalDateTime.parse( o.toString().replace( ' ', 'T' ) );
    }

    private static Integer toInt( Object o ) {
        return o == null ? null : ( (Number) o ).intValue();
    }

    private static BigDecimal toMoney( Object o ) {
        if ( o == null ) {
            return null;
        }
        return o instanceof BigDecimal bd ? bd : new BigDecimal( o.toString() );
    }
}
