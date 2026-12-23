
package com.macbackpackers.beans.cloudbeds.responses;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.builder.ToStringBuilder;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.macbackpackers.services.EdinburghVisitorLevyCalculator;

public class Reservation extends CloudbedsJsonResponse {

    private static final Pattern VCC_CHARGE_AS_OF_PATTERN = Pattern.compile(
            "You may charge it as of\\s+(\\d{4}-\\d{2}-\\d{2})", Pattern.CASE_INSENSITIVE );

    private String reservationId;
    private String status;
    private String firstName;
    private String lastName;
    private String email;
    private String countryName;
    private String customerId;
    private BigDecimal grandTotal;
    private String bookingDeposit;
    private BigDecimal balanceDue;
    private String bookingVia;
    private String checkinDate;
    private String checkoutDate;
    private String nights;
    private String cancellationDate;
    private String sourceName;
    private String source;
    private String isRootSource;
    private String identifier;
    private String specialRequests;
    private String thirdPartyIdentifier;
    private String bookingDateHotelTime;
    private String usedRoomTypes;
    private Integer kidsNumber;
    private Integer adultsNumber;
    private String channelName;
    private String channelPaymentType;
    private BigDecimal channelPriceListed;
    private BigDecimal channelCommission;
    private BigDecimal channelBalance;
    private String isHotelCollectBooking;
    private BigDecimal paidValue;
    private BigDecimal roomsTotal;
    private List<BookingRoom> bookingRooms;
    private List<BookingNote> notes;
    private String creditCardId;
    private String creditCardType;
    private String creditCardLast4Digits;
    private BookingSource selectedSource;
    private String documentNumber;
    private BalanceDetails balanceDetails;
    private List<Guest> additionalGuests;

    public String getReservationId() {
        return reservationId;
    }

    public void setReservationId( String reservationId ) {
        this.reservationId = reservationId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus( String status ) {
        this.status = status;
    }

    public String getFirstName() {
        return firstName;
    }

    public void setFirstName( String firstName ) {
        this.firstName = firstName;
    }

    public String getLastName() {
        return lastName;
    }

    public void setLastName( String lastName ) {
        this.lastName = lastName;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail( String email ) {
        this.email = email;
    }

    public String getCountryName() {
        return countryName;
    }

    public void setCountryName( String countryName ) {
        this.countryName = countryName;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId( String customerId ) {
        this.customerId = customerId;
    }

    public BigDecimal getGrandTotal() {
        return grandTotal == null ? null : grandTotal.setScale( 2, RoundingMode.HALF_UP );
    }

    public void setGrandTotal( BigDecimal grandTotal ) {
        this.grandTotal = grandTotal;
    }

    public String getBookingDeposit() {
        return bookingDeposit;
    }

    public void setBookingDeposit( String bookingDeposit ) {
        this.bookingDeposit = bookingDeposit;
    }

    public BigDecimal getBalanceDue() {
        return balanceDue == null ? null : balanceDue.setScale( 2, RoundingMode.HALF_UP );
    }

    public void setBalanceDue( BigDecimal balanceDue ) {
        this.balanceDue = balanceDue;
    }

    /**
     * Returns true iff balance due is 0 (or negative)
     * 
     * @return if anything is still left to be paid on booking
     */
    public boolean isPaid() {
        return getBalanceDue().compareTo( BigDecimal.ZERO ) <= 0;
    }

    /**
     * Return true iff this is a non-refundable booking.
     * 
     * @return true if non-refundable; false otherwise
     */
    public boolean isNonRefundable() {
        return StringUtils.containsIgnoreCase( getUsedRoomTypes(), "Non-refundable" )
                || "nonref".equalsIgnoreCase( getUsedRoomTypes() );
    }

    public String getBookingVia() {
        return bookingVia;
    }

    public void setBookingVia( String bookingVia ) {
        this.bookingVia = bookingVia;
    }

    public String getCheckinDate() {
        return checkinDate;
    }

    public Date getCheckinDateAsDate() {
        return parseISODate( getCheckinDate() );        
    }

    public LocalDate getCheckinDateAsLocalDate() {
        return LocalDate.parse( getCheckinDate() );        
    }

    public void setCheckinDate( String checkinDate ) {
        this.checkinDate = checkinDate;
    }

    public String getCheckoutDate() {
        return checkoutDate;
    }

    public Date getCheckoutDateAsDate() {
        return parseISODate( getCheckoutDate() );
    }

    public LocalDate getCheckoutDateAsLocalDate() {
        return LocalDate.parse( getCheckoutDate() );        
    }

    public void setCheckoutDate( String checkoutDate ) {
        this.checkoutDate = checkoutDate;
    }

    public boolean isCheckinDateTodayOrInPast() {
        return LocalDate.parse( getCheckinDate() ).compareTo( LocalDate.now() ) <= 0;
    }

    public boolean isCheckinDateInAugust() {
        return LocalDate.parse( getCheckinDate() ).getMonth() == Month.AUGUST;
    }

    public String getNights() {
        return nights;
    }

    public void setNights( String nights ) {
        this.nights = nights;
    }

    public String getCancellationDate() {
        return cancellationDate;
    }

    public Date getCancellationDateAsDate() {
        return parseISODateTime( getCancellationDate() );        
    }

    public LocalDateTime getCancellationDateTime() {
        return LocalDateTime.parse( getCancellationDate(), DateTimeFormatter.ofPattern( "yyyy-MM-dd HH:mm:ss" ) );
    }

    public void setCancellationDate( String cancellationDate ) {
        this.cancellationDate = cancellationDate;
    }

    private static Date parseISODate( String dateValue ) {
        return dateValue == null ? null
                : Date.from( LocalDate.from( DateTimeFormatter.ISO_LOCAL_DATE.parse( dateValue ) )
                        .atStartOfDay().toInstant( ZoneOffset.UTC ) );
    }

    private static Date parseISODateTime( String dateValue ) {
        return dateValue == null ? null
                : Date.from( LocalDate.from( DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").parse( dateValue ) )
                        .atStartOfDay().toInstant( ZoneOffset.UTC ) );
    }

    /**
     * Returns true iff the cancellation date/time falls within the late-cancellation window from
     * the checkin date (at 3pm).
     * 
     * @param hoursBefore3pmOnCheckinDate number of hours prior to checkin date for
     *            late-cancellation
     * @return true if cancellation date occurs after the late-cancellation window begins
     */
    public boolean isLateCancellation( int hoursBefore3pmOnCheckinDate ) {
        // compare checkin-date (3pm)
        LocalDateTime checkinDateTime = LocalDateTime.parse( getCheckinDate() + "T15:00:00",
                DateTimeFormatter.ISO_LOCAL_DATE_TIME );

        return getCancellationDateTime().plusHours( hoursBefore3pmOnCheckinDate )
                .compareTo( checkinDateTime ) > 0;
    }

    public String getSourceName() {
        return sourceName;
    }

    public void setSourceName( String sourceName ) {
        this.sourceName = sourceName;
    }

    public String getSource() {
        return source;
    }

    public void setSource( String source ) {
        this.source = source;
    }

    public String getIsRootSource() {
        return isRootSource;
    }

    public void setIsRootSource( String isRootSource ) {
        this.isRootSource = isRootSource;
    }

    public String getIdentifier() {
        return identifier;
    }

    public void setIdentifier( String identifier ) {
        this.identifier = identifier;
    }

    public String getThirdPartyIdentifier() {
        return thirdPartyIdentifier;
    }

    public void setThirdPartyIdentifier( String thirdPartyIdentifier ) {
        this.thirdPartyIdentifier = thirdPartyIdentifier;
    }

    public String getSpecialRequests() {
        return specialRequests;
    }

    public void setSpecialRequests( String specialRequests ) {
        this.specialRequests = specialRequests;
    }

    public String getBookingDateHotelTime() {
        return bookingDateHotelTime;
    }

    public void setBookingDateHotelTime( String bookingDateHotelTime ) {
        this.bookingDateHotelTime = bookingDateHotelTime;
    }

    public LocalDate getBookingDateAsLocalDate() {
        return LocalDate.parse( getBookingDateHotelTime().substring( 0, 10 ) );
    }

    public String getUsedRoomTypes() {
        return usedRoomTypes;
    }

    public void setUsedRoomTypes( String usedRoomTypes ) {
        this.usedRoomTypes = usedRoomTypes;
    }

    public Integer getKidsNumber() {
        return kidsNumber;
    }

    public void setKidsNumber( Integer kidsNumber ) {
        this.kidsNumber = kidsNumber;
    }

    public Integer getAdultsNumber() {
        return adultsNumber;
    }

    public void setAdultsNumber( Integer adultsNumber ) {
        this.adultsNumber = adultsNumber;
    }

    public String getChannelName() {
        return channelName;
    }

    public void setChannelName( String channelName ) {
        this.channelName = channelName;
    }

    public String getChannelPaymentType() {
        return channelPaymentType;
    }

    public void setChannelPaymentType( String channelPaymentType ) {
        this.channelPaymentType = channelPaymentType;
    }

    public BigDecimal getChannelPriceListed() {
        return channelPriceListed;
    }

    public void setChannelPriceListed( BigDecimal channelPriceListed ) {
        this.channelPriceListed = channelPriceListed;
    }

    public BigDecimal getChannelCommission() {
        return channelCommission;
    }

    public void setChannelCommission( BigDecimal channelCommission ) {
        this.channelCommission = channelCommission;
    }

    public BigDecimal getChannelBalance() {
        return channelBalance;
    }

    public void setChannelBalance( BigDecimal channelBalance ) {
        this.channelBalance = channelBalance;
    }

    public String getIsHotelCollectBooking() {
        return isHotelCollectBooking;
    }

    public void setIsHotelCollectBooking( String isHotelCollectBooking ) {
        this.isHotelCollectBooking = isHotelCollectBooking;
    }

    public boolean isHotelCollectBooking() {
        return "1".equals( getIsHotelCollectBooking() );
    }

    public boolean isChannelCollectBooking() {
        return ("Channel".equals( getChannelPaymentType() ) && false == isHotelCollectBooking())
                || "Airbnb (API)".equals( getSourceName() ); // Airbnb is channel-collect apparently
    }

    public BigDecimal getPaidValue() {
        return paidValue;
    }

    public void setPaidValue( BigDecimal paidValue ) {
        this.paidValue = paidValue;
    }

    public BigDecimal getRoomsTotal() {
        return roomsTotal;
    }

    public void setRoomsTotal( BigDecimal roomsTotal ) {
        this.roomsTotal = roomsTotal;
    }

    public List<BookingRoom> getBookingRooms() {
        return bookingRooms;
    }

    public void setBookingRooms( List<BookingRoom> bookingRooms ) {
        this.bookingRooms = bookingRooms;
    }

    public List<BookingNote> getNotes() {
        return notes;
    }

    public void setNotes( List<BookingNote> notes ) {
        this.notes = notes;
    }

    /**
     * Returns concatenated list of notes.
     * 
     * @return notes (or null if none found)
     */
    public String getNotesAsString() {
        if ( getNotes() == null || getNotes().isEmpty() ) {
            return null; // nothing to show
        }
        StringBuffer result = new StringBuffer();
        for ( BookingNote note : getNotes() ) {
            if ( !note.isArchived() ) {
                result.append( note ).append( "\n" );
            }
        }
        return result.toString();
    }

    public boolean isCardDetailsPresent() {
        return creditCardId != null;
    }

    public String getCreditCardId() {
        return creditCardId;
    }

    public void setCreditCardId( String creditCardId ) {
        this.creditCardId = creditCardId;
    }

    public String getCreditCardType() {
        return creditCardType;
    }

    public void setCreditCardType( String creditCardType ) {
        this.creditCardType = creditCardType;
    }

    public String getCreditCardLast4Digits() {
        return creditCardLast4Digits;
    }

    public void setCreditCardLast4Digits( String creditCardLast4Digits ) {
        this.creditCardLast4Digits = creditCardLast4Digits;
    }

    public BookingSource getSelectedSource() {
        return selectedSource;
    }

    public void setSelectedSource( BookingSource selectedSource ) {
        this.selectedSource = selectedSource;
    }

    public String getDocumentNumber() {
        return documentNumber;
    }

    public void setDocumentNumber( String documentNumber ) {
        this.documentNumber = documentNumber;
    }

    public BalanceDetails getBalanceDetails() {
        return balanceDetails;
    }

    public void setBalanceDetails( BalanceDetails balanceDetails ) {
        this.balanceDetails = balanceDetails;
    }

    public List<Guest> getAdditionalGuests() {
        return additionalGuests;
    }

    public void setAdditionalGuests( List<Guest> additionalGuests ) {
        this.additionalGuests = additionalGuests;
    }

    /**
     * Non-deleted guests listed under Guest Details ({@code additional_guests}).
     */
    public List<Guest> getNamedGuests() {
        if ( additionalGuests == null ) {
            return Collections.emptyList();
        }
        return additionalGuests.stream()
                .filter( g -> false == g.isDeleted() )
                .collect( Collectors.toList() );
    }

    /**
     * True when guest headcount matches named guests and every named guest has identity docs
     * (same criteria as Tampermonkey CloudbedsDisplayGuestRegistrationComplete).
     * Document number is optional for UK/Ireland issuing country.
     */
    public boolean isGuestRegistrationComplete() {
        List<Guest> guests = getNamedGuests();
        if ( getNumberOfGuests() > guests.size() ) {
            return false;
        }
        return guests.stream().allMatch( Guest::isIdentityDocumentComplete );
    }

    /**
     * Returns the visitor levy total from balance_details.tax_breakdown for any
     * Edinburgh Visitor Levy tax line (matched by label substring, not year-specific name).
     */
    public BigDecimal getVisitorLevyTotal() {
        if ( balanceDetails == null || balanceDetails.getTaxBreakdown() == null ) {
            return BigDecimal.ZERO.setScale( 2, RoundingMode.HALF_UP );
        }
        return balanceDetails.getTaxBreakdown().stream()
                .filter( item -> EdinburghVisitorLevyCalculator.isVisitorLevyLabel( item.getName() ) )
                .map( TaxBreakdownItem::getAmount )
                .filter( amount -> amount != null )
                .reduce( BigDecimal.ZERO, BigDecimal::add )
                .setScale( 2, RoundingMode.HALF_UP );
    }

    /**
     * Returns the room VAT total from balance_details.tax_breakdown.
     */
    public BigDecimal getVatTotal() {
        if ( balanceDetails == null || balanceDetails.getTaxBreakdown() == null ) {
            return BigDecimal.ZERO.setScale( 2, RoundingMode.HALF_UP );
        }
        return balanceDetails.getTaxBreakdown().stream()
                .filter( item -> "VAT".equals( item.getName() ) )
                .map( TaxBreakdownItem::getAmount )
                .filter( amount -> amount != null )
                .reduce( BigDecimal.ZERO, BigDecimal::add )
                .setScale( 2, RoundingMode.HALF_UP );
    }

    /**
     * Returns the amount of the first night for this booking.
     * 
     * @param gson Gson encoder/decoder
     * @return non-null amount
     */
    public BigDecimal getRateFirstNight( Gson gson ) {
        return getBookingRooms().stream()
                .flatMap( br -> StreamSupport.stream( gson.fromJson(
                        br.getDetailedRates(), JsonArray.class ).spliterator(), false ) )
                .map( dr -> dr.getAsJsonObject() )
                .filter( dr -> getCheckinDate().equals( dr.get( "date" ).getAsString() ) )
                .map( dr -> dr.get( "rate" ).getAsBigDecimal() )
                .reduce( BigDecimal.ZERO, BigDecimal::add )
                .setScale( 2, RoundingMode.HALF_UP );
    }

    /**
     * Returns nightly accommodation rates summed across all booking rooms, keyed by date.
     *
     * @param gson Gson encoder/decoder
     * @return map of date to total rate for that night
     */
    public Map<LocalDate, BigDecimal> getRatesByDate( Gson gson ) {
        return sumRatesByDate( gson, false );
    }

    /**
     * Nightly accommodation rates for Edinburgh Visitor Levy: same as
     * {@link #getRatesByDate(Gson)} but skipping Splits and paid-bed placeholder rooms.
     *
     * @param gson Gson encoder/decoder
     * @return map of date to levy-eligible rate for that night
     */
    public Map<LocalDate, BigDecimal> getLevyRatesByDate( Gson gson ) {
        return sumRatesByDate( gson, true );
    }

    private Map<LocalDate, BigDecimal> sumRatesByDate( Gson gson, boolean levyOnly ) {
        Map<LocalDate, BigDecimal> ratesByDate = new LinkedHashMap<>();
        if ( getBookingRooms() == null ) {
            return ratesByDate;
        }
        for ( BookingRoom bookingRoom : getBookingRooms() ) {
            if ( bookingRoom.getDetailedRates() == null ) {
                continue;
            }
            if ( levyOnly && bookingRoom.isExcludedFromVisitorLevy() ) {
                continue;
            }
            StreamSupport.stream( gson.fromJson( bookingRoom.getDetailedRates(), JsonArray.class ).spliterator(), false )
                    .map( dr -> dr.getAsJsonObject() )
                    .forEach( dr -> {
                        LocalDate date = LocalDate.parse( dr.get( "date" ).getAsString() );
                        BigDecimal rate = dr.get( "rate" ).getAsBigDecimal();
                        ratesByDate.merge( date, rate, BigDecimal::add );
                    } );
        }
        return ratesByDate;
    }

    public boolean isHostelworldBooking() {
        return getSourceName() != null && getSourceName().startsWith( "Hostelworld" );
    }

    public boolean isAirbnbBooking() {
        return getSourceName() != null && getSourceName().startsWith( "Airbnb" );
    }

    public boolean isBookingDotComBooking() {
        return getSourceName() != null && getSourceName().startsWith( "Booking.com" );
    }

    public boolean isAgodaPricelineBooking() {
        return getSourceName() != null && getSourceName().startsWith( "Agoda" );
    }

    /**
     * OTA sources where EVL is carved out of a fixed channel total (inclusive tax in Cloudbeds).
     */
    public boolean isInclusiveTaxBooking() {
        return isBookingDotComBooking() || isAgodaPricelineBooking();
    }

    public boolean isCanceledOrNoShow() {
        return "canceled".equalsIgnoreCase( getStatus() ) || "no_show".equalsIgnoreCase( getStatus() );
    }

    /**
     * Returns true if first or last name contains LT by itself (long-term resident).
     */
    public boolean isLongTermer() {
        return Arrays.asList( StringUtils.defaultString( getFirstName() ).toUpperCase().split( " " ) ).contains( "LT" )
                || Arrays.asList( StringUtils.defaultString( getLastName() ).toUpperCase().split( " " ) ).contains( "LT" );
    }

    public int getNumberOfGuests() {
        return (getAdultsNumber() == null ? 0 : getAdultsNumber())
                + (getKidsNumber() == null ? 0 : getKidsNumber());

    }

    public boolean isPrepaid() {
        return getSpecialRequests() != null && (
                getSpecialRequests().contains( "You have received a virtual credit card for this reservation" ) ||
                getSpecialRequests().contains( "THIS RESERVATION HAS BEEN PRE-PAID" ) ||
                getSpecialRequests().contains( "The VCC shown is still not active" ));
    }

    /**
     * Parses the Booking.com VCC “charge as of” date from special requests, e.g.
     * {@code You may charge it as of 2026-12-12}.
     *
     * @return charge-as-of date, or null if absent / unparseable
     */
    public LocalDate getVirtualCardChargeAsOfDate() {
        if ( StringUtils.isBlank( getSpecialRequests() ) ) {
            return null;
        }
        Matcher m = VCC_CHARGE_AS_OF_PATTERN.matcher( getSpecialRequests() );
        if ( false == m.find() ) {
            return null;
        }
        try {
            return LocalDate.parse( m.group( 1 ), DateTimeFormatter.ISO_LOCAL_DATE );
        }
        catch ( DateTimeParseException e ) {
            return null;
        }
    }

    /**
     * True when this prepaid VCC may be charged on {@code onDate}.
     * <ul>
     * <li>If a charge-as-of date is present → chargeable when {@code onDate >= chargeAsOf}</li>
     * <li>If missing charge-as-of and text says the VCC is still not active → not chargeable</li>
     * <li>If prepaid with neither of the above → chargeable (older wording)</li>
     * </ul>
     */
    public boolean isVirtualCardChargeableOn( LocalDate onDate ) {
        if ( onDate == null || false == isPrepaid() ) {
            return false;
        }
        LocalDate chargeAsOf = getVirtualCardChargeAsOfDate();
        if ( chargeAsOf != null ) {
            return false == onDate.isBefore( chargeAsOf );
        }
        if ( getSpecialRequests() != null
                && getSpecialRequests().contains( "The VCC shown is still not active" ) ) {
            return false;
        }
        return true;
    }

    /**
     * Certain BDC reservations marked as "channel-collect" which aren't actually channel collect;
     * at least not at the time of checkin. I believe that "smart-flex" reservations which have canceled bookings
     * replaced with new bookings can be hotel-collect, but if the new bookings are also canceled and they're
     * not able to be filled before the checkin date, then this reverts to a channel-collect with the VCC
     * appropriately funded. As it stands, we need to determine this before the guest checks in - so
     * this is the checks whether it's a smart flex and if the VCC has any funds on it.
     *
     * @return true if smart flex and VCC contains moneys
     */
    public boolean isPossibleHotelCollectSmartFlexReservation() {
        return getSpecialRequests() != null && getSourceName().contains( "Booking.com" )
                && isChannelCollectBooking()
                && getSpecialRequests().contains( "This is a Smart Flex reservation" )
                && getSpecialRequests().contains( "You can charge 0.00 GBP" );
    }

    /**
     * Searches all notes for the given substring.
     * 
     * @param substr substring to match
     * @return true if at least one note contains substring, false otherwise
     */
    public boolean containsNote( String substr ) {
        return getNotes() != null && getNotes().stream()
                .filter( n -> n.getNotes().contains( substr ) )
                .findFirst()
                .isPresent();
    }

    @Override
    public String toString() {
        return ToStringBuilder.reflectionToString( this );
    }
}
