package com.macbackpackers.services;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.lang3.StringUtils;

import com.macbackpackers.beans.AirbnbPayment;

/**
 * Parses Airbnb transaction CSV exports into one consolidated row per confirmation code.
 */
public final class AirbnbCsvParser {

    public static final String TYPE_RESERVATION = "Reservation";
    public static final String TYPE_PAYOUT = "Payout";
    public static final String TYPE_RESOLUTION = "Resolution Adjustment";
    public static final String TYPE_CANCELLATION_FEE = "Cancellation Fee";
    public static final String TYPE_ADJUSTMENT = "Adjustment";

    private AirbnbCsvParser() {
    }

    public static class ParseResult {
        private final List<AirbnbPayment> payments = new ArrayList<>();
        private final List<String> errors = new ArrayList<>();
        /** Codes whose payout group failed validation; they must not be auto-posted. */
        private final Set<String> unverifiedCodes = new LinkedHashSet<>();

        public List<AirbnbPayment> getPayments() {
            return payments;
        }

        public List<String> getErrors() {
            return errors;
        }

        public Set<String> getUnverifiedCodes() {
            return unverifiedCodes;
        }
    }

    public static ParseResult parse( String csvContent ) throws IOException {
        ParseResult result = new ParseResult();
        if ( StringUtils.isBlank( csvContent ) ) {
            result.getErrors().add( "CSV content is empty" );
            return result;
        }
        // Strip UTF-8 BOM if present
        String cleaned = csvContent.charAt( 0 ) == '\uFEFF' ? csvContent.substring( 1 ) : csvContent;

        Map<String, List<CSVRecord>> byConfirmation = new LinkedHashMap<>();
        List<CSVRecord> allRecords = new ArrayList<>();
        boolean completedExport = false;
        try ( CSVParser parser = CSVFormat.DEFAULT.withFirstRecordAsHeader().withIgnoreEmptyLines()
                .withTrim().parse( new StringReader( cleaned ) ) ) {
            Map<String, Integer> headerMap = parser.getHeaderMap();
            requireHeader( headerMap, "Confirmation Code" );
            requireHeader( headerMap, "Guest" );
            requireHeader( headerMap, "Start date" );
            requireHeader( headerMap, "End date" );
            requireHeader( headerMap, "Amount" );
            requireHeader( headerMap, "Service fee" );
            requireHeader( headerMap, "Gross earnings" );
            // Only a completed payout export carries "Paid out" per payout row.
            completedExport = headerMap.containsKey( "Paid out" );

            for ( CSVRecord record : parser ) {
                allRecords.add( record );
                String type = StringUtils.trimToEmpty( record.get( "Type" ) );
                if ( TYPE_PAYOUT.equalsIgnoreCase( type ) ) {
                    continue;
                }
                String confirmation = StringUtils.trimToEmpty( getOptional( record, "Confirmation Code" ) );
                if ( confirmation.isEmpty() ) {
                    continue;
                }
                byConfirmation.computeIfAbsent( confirmation, k -> new ArrayList<>() ).add( record );
            }
        }

        PaidOutAnalysis paidOut = completedExport ? analysePaidOut( allRecords ) : PaidOutAnalysis.none();
        for ( Map.Entry<String, List<CSVRecord>> entry : byConfirmation.entrySet() ) {
            try {
                AirbnbPayment payment = consolidate( entry.getKey(), entry.getValue() );
                payment.setPaidOutYn( paidOut.paidCodes.contains( entry.getKey() ) ? "Y" : "N" );
                if ( paidOut.unverifiedCodes.contains( entry.getKey() ) ) {
                    result.getUnverifiedCodes().add( entry.getKey() );
                    payment.setProcessingStatus( AirbnbPayment.STATUS_NEEDS_REVIEW );
                    payment.setStatusReason( paidOut.reasons.get( entry.getKey() ) );
                }
                result.getPayments().add( payment );
            }
            catch ( Exception e ) {
                result.getErrors().add( entry.getKey() + ": " + e.getMessage() );
            }
        }
        return result;
    }

    private static void requireHeader( Map<String, Integer> headerMap, String name ) {
        if ( headerMap == null || false == headerMap.containsKey( name ) ) {
            throw new IllegalArgumentException( "Missing required CSV column: " + name );
        }
    }

    private static AirbnbPayment consolidate( String confirmation, List<CSVRecord> records )
            throws ParseException {
        AirbnbPayment payment = new AirbnbPayment();
        payment.setConfirmationCode( confirmation );

        boolean hasReservation = false;
        boolean hasResolution = false;
        boolean hasCancellation = false;
        boolean hasAdjustment = false;
        BigDecimal netAmount = BigDecimal.ZERO;
        BigDecimal netFee = BigDecimal.ZERO;
        BigDecimal netGross = BigDecimal.ZERO;
        CSVRecord reservationLine = null;

        List<String> types = new ArrayList<>();
        for ( CSVRecord record : records ) {
            String type = StringUtils.trimToEmpty( getOptional( record, "Type" ) );
            types.add( type );
            if ( TYPE_RESERVATION.equalsIgnoreCase( type ) ) {
                hasReservation = true;
                if ( reservationLine == null ) {
                    reservationLine = record;
                }
            }
            else if ( TYPE_RESOLUTION.equalsIgnoreCase( type ) ) {
                hasResolution = true;
            }
            else if ( TYPE_CANCELLATION_FEE.equalsIgnoreCase( type ) ) {
                hasCancellation = true;
            }
            else if ( TYPE_ADJUSTMENT.equalsIgnoreCase( type ) ) {
                hasAdjustment = true;
            }
            netAmount = netAmount.add( parseMoney( getOptional( record, "Amount" ) ) );
            netFee = netFee.add( parseMoney( getOptional( record, "Service fee" ) ) );
            netGross = netGross.add( parseMoney( getOptional( record, "Gross earnings" ) ) );
        }

        payment.setHasReservation( hasReservation ? "Y" : "N" );
        payment.setHasResolutionAdjustment( hasResolution ? "Y" : "N" );
        payment.setHasCancellationFee( hasCancellation ? "Y" : "N" );
        payment.setHasAdjustment( hasAdjustment ? "Y" : "N" );
        payment.setLineTypes( types.stream().distinct().collect( Collectors.joining( "," ) ) );
        payment.setNetAmount( netAmount.setScale( 2, RoundingMode.HALF_UP ) );
        payment.setNetServiceFee( netFee.setScale( 2, RoundingMode.HALF_UP ) );
        payment.setNetGrossEarnings( netGross.setScale( 2, RoundingMode.HALF_UP ) );

        CSVRecord identity = reservationLine != null ? reservationLine : records.get( 0 );
        String guest = StringUtils.trimToNull( getOptional( identity, "Guest" ) );
        String start = StringUtils.trimToNull( getOptional( identity, "Start date" ) );
        String end = StringUtils.trimToNull( getOptional( identity, "End date" ) );
        if ( hasReservation ) {
            if ( guest == null || start == null || end == null ) {
                throw new IllegalArgumentException( "Reservation line missing Guest/Start date/End date" );
            }
            String amountRaw = StringUtils.trimToNull( getOptional( identity, "Amount" ) );
            String feeRaw = StringUtils.trimToNull( getOptional( identity, "Service fee" ) );
            String grossRaw = StringUtils.trimToNull( getOptional( identity, "Gross earnings" ) );
            if ( amountRaw == null || feeRaw == null || grossRaw == null ) {
                throw new IllegalArgumentException(
                        "Reservation line missing Amount/Service fee/Gross earnings" );
            }
            payment.setAmount( parseMoney( amountRaw ) );
            payment.setServiceFee( parseMoney( feeRaw ) );
            payment.setGrossEarnings( parseMoney( grossRaw ) );
        }
        payment.setGuestName( guest );
        payment.setStartDate( start == null ? null : parseDate( start ) );
        payment.setEndDate( end == null ? null : parseDate( end ) );
        String booked = StringUtils.trimToNull( getOptional( identity, "Booking date" ) );
        payment.setBookedDate( booked == null ? null : parseDate( booked ) );
        return payment;
    }

    /**
     * Auto-eligible for child job without manual review: single Reservation line, no siblings,
     * positive chosen post amount.
     */
    public static boolean isAutoEligible( AirbnbPayment payment ) {
        if ( payment == null ) {
            return false;
        }
        if ( false == payment.isYn( payment.getHasReservation() ) ) {
            return false;
        }
        if ( payment.isYn( payment.getHasResolutionAdjustment() )
                || payment.isYn( payment.getHasCancellationFee() )
                || payment.isYn( payment.getHasAdjustment() ) ) {
            return false;
        }
        BigDecimal post = payment.getPostAmount();
        return post != null && post.compareTo( BigDecimal.ZERO ) > 0;
    }

    /** Result of validating payout groups in a completed export. */
    static final class PaidOutAnalysis {
        final Set<String> paidCodes = new HashSet<>();
        final Set<String> unverifiedCodes = new HashSet<>();
        final Map<String, String> reasons = new HashMap<>();

        static PaidOutAnalysis none() {
            return new PaidOutAnalysis();
        }
    }

    /**
     * Completed exports are reverse chronological. Each Payout row's "Paid out" equals the sum of
     * "Amount" on the rows below it, up to the next Payout row (or end of file). Rows above the first
     * Payout row are not yet remitted. A code is paid only when all of its rows sit in verified
     * groups. A group whose cent-level sum does not match, or where dates increase going down the file,
     * is unverified and its codes are not marked paid.
     */
    static PaidOutAnalysis analysePaidOut( List<CSVRecord> records ) {
        PaidOutAnalysis out = new PaidOutAnalysis();
        int n = records.size();
        List<Integer> payoutRows = new ArrayList<>();
        for ( int i = 0; i < n; i++ ) {
            if ( isPayoutRow( records.get( i ) ) ) {
                payoutRows.add( i );
            }
        }
        if ( payoutRows.isEmpty() ) {
            return out;
        }

        int[] groupOf = new int[n];
        Arrays.fill( groupOf, -1 );
        String[] rowNote = new String[n];
        boolean[] rowBad = new boolean[n];
        List<Boolean> badGroup = new ArrayList<>();
        List<String> groupNote = new ArrayList<>();
        for ( int g = 0; g < payoutRows.size(); g++ ) {
            int start = payoutRows.get( g );
            int end = g + 1 < payoutRows.size() ? payoutRows.get( g + 1 ) : n;
            groupOf[start] = g;
            BigDecimal sum = BigDecimal.ZERO;
            for ( int i = start + 1; i < end; i++ ) {
                groupOf[i] = g;
                sum = sum.add( parseMoney( getOptional( records.get( i ), "Amount" ) ) );
            }
            CSVRecord payout = records.get( start );
            BigDecimal paid = parseMoney( getOptional( payout, "Paid out" ) );
            boolean bad = sum.compareTo( paid ) != 0;
            badGroup.add( bad );
            groupNote.add( bad ? "payout " + getOptional( payout, "Date" ) + " paid " + paid
                    + " but rows below sum to " + sum : null );
        }

        LocalDate prev = null;
        for ( int i = 0; i < n; i++ ) {
            LocalDate d = recordDate( records.get( i ) );
            if ( d == null ) {
                flagRow( i, "unreadable Date", groupOf, rowNote, rowBad, badGroup, groupNote );
                continue;
            }
            if ( prev != null && d.isAfter( prev ) ) {
                String note = "dates not reverse chronological at " + d;
                flagRow( i - 1, note, groupOf, rowNote, rowBad, badGroup, groupNote );
                flagRow( i, note, groupOf, rowNote, rowBad, badGroup, groupNote );
            }
            prev = d;
        }

        Map<String, Boolean> allRowsVerified = new HashMap<>();
        for ( int i = 0; i < n; i++ ) {
            CSVRecord record = records.get( i );
            if ( isPayoutRow( record ) ) {
                continue;
            }
            String code = StringUtils.trimToEmpty( getOptional( record, "Confirmation Code" ) );
            if ( code.isEmpty() ) {
                continue;
            }
            int g = groupOf[i];
            boolean unverified = rowBad[i] || ( g >= 0 && badGroup.get( g ) );
            allRowsVerified.merge( code, g >= 0 && false == unverified, Boolean::logicalAnd );
            if ( unverified ) {
                out.unverifiedCodes.add( code );
                String note = g >= 0 ? groupNote.get( g ) : rowNote[i];
                out.reasons.putIfAbsent( code, "Airbnb payout group not verified: " + note );
            }
        }
        for ( Map.Entry<String, Boolean> e : allRowsVerified.entrySet() ) {
            if ( e.getValue() && false == out.unverifiedCodes.contains( e.getKey() ) ) {
                out.paidCodes.add( e.getKey() );
            }
        }
        return out;
    }

    private static void flagRow( int row, String note, int[] groupOf, String[] rowNote, boolean[] rowBad,
            List<Boolean> badGroup, List<String> groupNote ) {
        if ( row < 0 ) {
            return;
        }
        int g = groupOf[row];
        if ( g >= 0 ) {
            badGroup.set( g, true );
            if ( groupNote.get( g ) == null ) {
                groupNote.set( g, note );
            }
        }
        else {
            rowBad[row] = true;
            rowNote[row] = note;
        }
    }

    private static boolean isPayoutRow( CSVRecord record ) {
        return TYPE_PAYOUT.equalsIgnoreCase( StringUtils.trimToEmpty( getOptional( record, "Type" ) ) );
    }

    private static LocalDate recordDate( CSVRecord record ) {
        String raw = StringUtils.trimToNull( getOptional( record, "Date" ) );
        if ( raw == null ) {
            return null;
        }
        try {
            return parseDate( raw ).toLocalDate();
        }
        catch ( ParseException e ) {
            return null;
        }
    }

    static BigDecimal parseMoney( String raw ) {
        if ( StringUtils.isBlank( raw ) ) {
            return BigDecimal.ZERO.setScale( 2, RoundingMode.HALF_UP );
        }
        String cleaned = raw.replace( ",", "" ).replace( "£", "" ).trim();
        return new BigDecimal( cleaned ).setScale( 2, RoundingMode.HALF_UP );
    }

    static Date parseDate( String raw ) throws ParseException {
        // Airbnb CSV uses MM/dd/yyyy
        SimpleDateFormat fmt = new SimpleDateFormat( "MM/dd/yyyy", Locale.US );
        fmt.setLenient( false );
        return new Date( fmt.parse( raw.trim() ).getTime() );
    }

    private static String getOptional( CSVRecord record, String name ) {
        try {
            return record.isMapped( name ) ? record.get( name ) : null;
        }
        catch ( IllegalArgumentException e ) {
            return null;
        }
    }
}
