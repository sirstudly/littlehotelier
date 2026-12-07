package com.macbackpackers.services;

import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.DataStoreFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.GmailScopes;
import com.google.api.services.gmail.model.ListMessagesResponse;
import com.google.api.services.gmail.model.Message;
import com.google.api.services.gmail.model.MessagePart;
import com.google.api.services.gmail.model.MessagePartHeader;
import com.google.api.services.gmail.model.Profile;
import com.macbackpackers.beans.CardDetails;
import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.exceptions.UnrecoverableFault;
import com.macbackpackers.ronbot.dto.GmailMessageDto;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;

import javax.mail.MessagingException;
import javax.mail.Session;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.activation.DataHandler;
import javax.activation.FileDataSource;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Uses the Gmail API to query a Gmail inbox. 
 * @link https://developers.google.com/gmail/api/quickstart/java
 */
@Service
public class GmailService {
    
    private final Logger LOGGER = LoggerFactory.getLogger( getClass() );

    /** Directory to store user credentials for this application. */
    @Value( "${user.credentials.directory}" )
    private String userCredentialsDirectory;

    /** This is the OAuth 2.0 Client ID used to login to Gmail */
    @Value( "${gmail.oauth.client.id.file}" )
    private String oauthClientIdFile;
    
    @Value( "${gmail.sendfrom.address}" )
    private String gmailSendAddress;
    
    @Value( "${gmail.sendfrom.name}" )
    private String gmailSendName;

    /** The default gmail user to query */
    private static final String GMAIL_USER = "me";

    /** String for matching emails against Booking.com */
    private final String BDC_MATCH_TEMPLATE = "(subject:\"Booking.com Booking # %s\" OR subject:\"Booking.com Modification for Booking # %s\") from:noreply@littlehotelier.com";
    
    private final String AGODA_PASSCODE_TEMPLATE = "subject:\"One-time passcode for YCS login\"";
    
    /** String for matching emails for LH security access */
    private final String LH_SECURITY_ACCESS = "subject:\"LittleHotelier - Security access required\" from:noreply@app.littlehotelier.com in:inbox"; 

    /** String for matching Hostelworld inbox login emails anywhere in the mailbox (including trash). */
    private final String HOSTELWORLD_LOGIN_INBOX = "subject:\"Login to Inbox\" from:noreply@hostelworld.com in:anywhere";

    /**
     * Tolerance when comparing a login email's internalDate with the time the login attempt started.
     * Hostelworld can send the email before the scraper records loginInitiatedAt (observed up to ~1.4s early).
     */
    private static final long LOGIN_EMAIL_CLOCK_SKEW_MILLIS = 5_000L;

    /** String for matching Datatrans PCI device activation emails */
    private final String HOSTELWORLD_DEVICE_ACTIVATION_INBOX =
            "subject:\"Device activation to reveal credit cards\" from:noreply@datatrans.biz in:inbox";

    /** Global instance of the JSON factory. */
    private static final JsonFactory JSON_FACTORY = GsonFactory.getDefaultInstance();

    /** Global instance of the HTTP transport. */
    private static HttpTransport HTTP_TRANSPORT;

    /** 
     * Global instance of the scopes required by this quickstart.
     *
     * If modifying these scopes, delete your previously saved credentials
     * at DATA_STORE_DIR
     */
    private static final List<String> READ_SEND_SCOPES =
        Arrays.asList(GmailScopes.GMAIL_READONLY, GmailScopes.GMAIL_COMPOSE);

    public GmailService() {
        try {
            HTTP_TRANSPORT = GoogleNetHttpTransport.newTrustedTransport();
        }
        catch ( GeneralSecurityException | IOException e ) {
            throw new UnrecoverableFault( e.getMessage(), e );
        }
    }

    /**
     * Creates an authorized Credential object. First time this runs will open a web window to
     * confirm authorisation. This only needs to be done once and the credentials can be copied
     * elsewhere.
     * 
     * @param directory directory holding credentials
     * @param scopes requested scopes
     * @return an authorized Credential object.
     * @throws IOException
     */
    public Credential authorize( String directory, List<String> scopes ) throws IOException {
        // Build flow and trigger user authorization request.
        GoogleAuthorizationCodeFlow flow =
                new GoogleAuthorizationCodeFlow.Builder(
                        HTTP_TRANSPORT, JSON_FACTORY, getGmailClientSecret(), scopes )
                .setDataStoreFactory(getCredentialsDataStoreFactory( directory ))
                .setAccessType("offline")
                .build();
        LocalServerReceiver receiver = new LocalServerReceiver.Builder().setPort(8888).build();
        Credential credential = new AuthorizationCodeInstalledApp(flow, receiver).authorize("user");
        LOGGER.info( "Credentials saved to " + directory );
        return credential;
    }

    /**
     * Build and return an authorized Gmail client service.
     * @return an authorized Gmail client service
     * @throws IOException
     */
    public Gmail connectAsClient() throws IOException {
        Credential credential = authorize( userCredentialsDirectory, READ_SEND_SCOPES );
        return new Gmail.Builder(HTTP_TRANSPORT, JSON_FACTORY, credential)
                .setApplicationName( "Query Email using Gmail API" )
                .build();
    }

    /**
     * Fetch the card details from the BDC email with the given booking reference.
     * 
     * @param bookingRef BDC booking reference
     * @return non-null card details (card details will be masked; last 4 digits visible)
     * @throws IOException on I/O error
     * @throws MissingUserDataException if no email messages found for the given bookingRef
     */
    public CardDetails fetchBdcCardDetailsFromBookingRef( String bookingRef ) throws IOException, MissingUserDataException {
        
        if ( false == bookingRef.startsWith( "BDC-" ) ) {
            throw new IllegalArgumentException( "Unsupporting booking " + bookingRef );
        }

        LOGGER.info( "Looking up BDC card details for booking " + bookingRef );
        String bookingId = bookingRef.substring( 4 ); // BDC-(bookingId)
        // if the booking was split; just take everything before the dash
        bookingId = findAndReturn( "([0-9]+)(\\-[0-9]{1})?", bookingId );
        Gmail service = connectAsClient();
        ListMessagesResponse listResponse = 
                service.users().messages()
                .list( GMAIL_USER )
                .setQ( String.format( BDC_MATCH_TEMPLATE, bookingId, bookingId ) )
                .execute();
        List<Message> messages = listResponse.getMessages();
        if ( messages == null || messages.size() == 0 ) {
            throw new MissingUserDataException( "No email messages found for BDC " + bookingId );
        }
        else {
            LOGGER.info( messages.size() + " messages:" );
            for ( Message message : messages ) {
                LOGGER.info( message.getId() + " - " + message.getThreadId() );
                String body = fetchMessageBody( service, message.getId(), bookingId );
                
                try {
                    return new CardDetails(
                            findAndReturn( "^Type \\.+: (.*)$", body ),
                            findAndReturn( "^Name \\.+: (.*)$", body ),
                            findAndReturn( "^Number \\.+: (.*)$", body ),
                            findAndReturn( "^Expiry \\.+: (.*)$", body ),
                            findAndReturn( "^CVC \\.+: (.*)$", body ) );
                }
                catch ( EmptyResultDataAccessException e ) {
                    LOGGER.info( "Unable to find card details for messsageId " + message.getId() + "; continuing", e );
                }
            }
        }
        throw new MissingUserDataException( "No valid emails found with card details for BDC " + bookingId );
    }

    /**
     * Fetch the passcode from Agoda if this is the first time logging in.
     * 
     * @return non-null passcode
     * @throws IOException on I/O error
     * @throws MissingUserDataException if no email messages found
     */
    public String fetchAgodaPasscode() throws IOException, MissingUserDataException {
        
        LOGGER.info( "Looking up Agoda passcode" );
        Gmail service = connectAsClient();
        ListMessagesResponse listResponse = 
                service.users().messages()
                .list( GMAIL_USER )
                .setQ( AGODA_PASSCODE_TEMPLATE )
                .execute();
        List<Message> messages = listResponse.getMessages();
        if ( messages == null || messages.size() == 0 ) {
            throw new MissingUserDataException( "No email messages found for Agoda passcode" );
        }
        else {
            LOGGER.info( messages.size() + " messages:" );
            for ( Message message : messages ) {
                LOGGER.info( message.getId() + " - " + message.getThreadId() );
                String body = fetchMessageBody( service, message.getId() );
                if ( body == null ) {
                    throw new EmptyResultDataAccessException( "No messages body found for Agoda passcode", 1 );
                }
                
                try {
                    LOGGER.info( body );
                    return findAndReturn( "^\\s*(\\d{6})$", body );
                }
                catch ( EmptyResultDataAccessException e ) {
                    LOGGER.info( "Unable to find card details for messsageId " + message.getId() + "; continuing", e );
                }
            }
        }
        throw new MissingUserDataException( "No valid emails found with Agoda passcode" );
    }

    /**
     * Returns the LH security token from the most recent email.
     * 
     * @return non-null security token
     * @throws IOException on I/O error
     * @throws EmptyResultDataAccessException if no message found
     */
    public String fetchLHSecurityToken() throws IOException, EmptyResultDataAccessException {
        for(int i = 0; i < 8; i++) {
            Gmail service = connectAsClient();
            ListMessagesResponse listResponse = 
                    service.users().messages()
                    .list( GMAIL_USER )
                    .setQ( LH_SECURITY_ACCESS )
                    .execute();
            List<Message> messages = listResponse.getMessages();
            if ( messages != null ) {
                LOGGER.info( messages.size() + " messages:" );
                for ( Message message : messages ) {
                    LOGGER.info( message.getId() + " - " + message.getThreadId() );
                    String body = fetchMessageBody( service, message.getId() );
                    if ( body == null ) {
                        throw new EmptyResultDataAccessException( "No body found in LH security token message?", 1 );
                    }
                    return findAndReturn( "^<strong>(\\d{6})</strong>$", body );
                }
            }
            
            // email hasn't arrived yet? backoff.. 30 sec
            try {
                LOGGER.info( "Email hasn't arrived yet, waiting a bit..." );
                Thread.sleep( 30000 );
            }
            catch ( InterruptedException e ) {
                // ignore
            }
        }
        throw new EmptyResultDataAccessException( "No LH security token messages found", 1 );
    }

    /**
     * Returns the login URL from the most recent Hostelworld login email sent at or after
     * {@code notBeforeEpochMillis}. Searches all labels including trash.
     *
     * @param notBeforeEpochMillis earliest acceptable email time (epoch millis), typically when
     *            credentials were accepted so a stale magic-link email is ignored
     * @return non-null login URL
     * @throws IOException on I/O error
     * @throws EmptyResultDataAccessException if no message found within timeout
     */
    public String fetchHostelworldLoginUrl( long notBeforeEpochMillis ) throws IOException, EmptyResultDataAccessException {
        // Gmail after: uses unix seconds; allow 2s skew so we don't miss the just-sent mail
        long afterEpochSeconds = Math.max( 0L, ( notBeforeEpochMillis / 1000L ) - 2L );
        String query = HOSTELWORLD_LOGIN_INBOX + " after:" + afterEpochSeconds;
        LOGGER.info( "Looking for Hostelworld login email with query: {}", query );

        for ( int i = 0 ; i < 8 ; i++ ) {
            Gmail service = connectAsClient();
            ListMessagesResponse listResponse =
                    service.users().messages()
                            .list( GMAIL_USER )
                            .setQ( query )
                            .setMaxResults( 5L )
                            .execute();
            List<Message> messages = listResponse.getMessages();
            if ( messages != null && !messages.isEmpty() ) {
                for ( Message message : messages ) {
                    Message fullMessage = service.users().messages()
                            .get( GMAIL_USER, message.getId() )
                            .setFormat( "full" )
                            .execute();
                    Long internalDate = fullMessage.getInternalDate();
                    LOGGER.info( "Candidate Hostelworld login message: {} - {} (internalDate={})",
                            message.getId(), message.getThreadId(), internalDate );
                    // Hostelworld sends the login email while the credentials POST is still in flight, so it can
                    // be stamped slightly before loginInitiatedAt is recorded (internalDate has 1s precision too).
                    if ( internalDate != null && internalDate < notBeforeEpochMillis - LOGIN_EMAIL_CLOCK_SKEW_MILLIS ) {
                        LOGGER.info( "Skipping message {} older than login attempt ({} < {} - {}ms skew)",
                                message.getId(), internalDate, notBeforeEpochMillis, LOGIN_EMAIL_CLOCK_SKEW_MILLIS );
                        continue;
                    }
                    String body = extractMessageBody( fullMessage );
                    if ( body == null ) {
                        LOGGER.info( "No body found in Hostelworld login message {}; continuing", message.getId() );
                        continue;
                    }
                    try {
                        return findAndReturn( "(https://inbox\\.hostelworld\\.com/login/[^\\s\"<>]+)", body );
                    }
                    catch ( EmptyResultDataAccessException e ) {
                        try {
                            return findAndReturn( "(https?://url[0-9]+\\.hostelworld\\.com/ls/click\\?[^\\s\"<>]+)", body );
                        }
                        catch ( EmptyResultDataAccessException e2 ) {
                            LOGGER.info( "Unable to find login URL in messageId {}; continuing", message.getId(), e2 );
                        }
                    }
                }
            }

            // email hasn't arrived yet? backoff.. 30 sec
            try {
                LOGGER.info( "Hostelworld login email hasn't arrived yet, waiting a bit..." );
                Thread.sleep( 30000 );
            }
            catch ( InterruptedException e ) {
                // ignore
            }
        }
        throw new EmptyResultDataAccessException( "No Hostelworld login messages found after " + notBeforeEpochMillis, 1 );
    }

    /**
     * Returns the device activation code from the most recent Datatrans PCI email.
     *
     * @return non-null 6-digit activation code
     * @throws IOException on I/O error
     * @throws EmptyResultDataAccessException if no message found within timeout
     */
    public String fetchHostelworldDeviceActivationCode() throws IOException, EmptyResultDataAccessException {
        for ( int i = 0 ; i < 8 ; i++ ) {
            Gmail service = connectAsClient();
            ListMessagesResponse listResponse =
                    service.users().messages()
                            .list( GMAIL_USER )
                            .setQ( HOSTELWORLD_DEVICE_ACTIVATION_INBOX )
                            .execute();
            List<Message> messages = listResponse.getMessages();
            if ( messages != null ) {
                LOGGER.info( messages.size() + " Datatrans activation messages:" );
                for ( Message message : messages ) {
                    LOGGER.info( message.getId() + " - " + message.getThreadId() );
                    String body = fetchMessageBody( service, message.getId() );
                    if ( body == null ) {
                        throw new EmptyResultDataAccessException( "No body found in Datatrans activation message?", 1 );
                    }
                    try {
                        return findAndReturn( "[?&]code=(\\d{6})", body );
                    }
                    catch ( EmptyResultDataAccessException e ) {
                        try {
                            return findAndReturn( "code=3D(\\d{6})", body );
                        }
                        catch ( EmptyResultDataAccessException e2 ) {
                            try {
                                return findAndReturn( "padding: 15px\">(\\d{6})</div>", body );
                            }
                            catch ( EmptyResultDataAccessException e3 ) {
                                try {
                                    return findAndReturn( "(?m)^\\s*(\\d{6})\\s*$", body );
                                }
                                catch ( EmptyResultDataAccessException e4 ) {
                                    LOGGER.info( "Unable to find activation code for messageId " + message.getId() + "; continuing", e4 );
                                }
                            }
                        }
                    }
                }
            }

            try {
                LOGGER.info( "Datatrans activation email hasn't arrived yet, waiting a bit..." );
                Thread.sleep( 30000 );
            }
            catch ( InterruptedException e ) {
                // ignore
            }
        }
        throw new EmptyResultDataAccessException( "No Datatrans device activation messages found", 1 );
    }

    /**
     * Sends an email from the current email address.
     * 
     * @param toAddress email address of the receiver
     * @param toName (optional) name for destination address
     * @param subject subject of the email
     * @param bodyText body text of the email
     * @throws IOException on send error
     * @throws MessagingException on message creation exception
     */
    public synchronized void sendEmail( String toAddress, String toName, String subject, String bodyText ) 
            throws MessagingException, IOException {
        if ( StringUtils.isBlank( toAddress ) || toAddress.contains( "@" ) == false ) {
            throw new MessagingException( "Invalid email address: " + toAddress );
        }
        Message message = createMessageWithEmail( createEmail( toAddress, toName, null, subject, bodyText ) );
        message = connectAsClient().users().messages().send( GMAIL_USER, message ).execute();
        LOGGER.info( "Sent message " + message.getId() + ": " + message.toPrettyString() );
    }

    /**
     * Sends an HTML email with a single file attachment.
     *
     * @param toAddress email address of the receiver
     * @param toName (optional) name for destination address
     * @param subject subject of the email
     * @param bodyHtml HTML body
     * @param attachment file to attach (must exist)
     * @param attachmentFilename filename shown to the recipient
     */
    public synchronized void sendEmail( String toAddress, String toName, String subject, String bodyHtml,
            File attachment, String attachmentFilename ) throws MessagingException, IOException {
        if ( StringUtils.isBlank( toAddress ) || toAddress.contains( "@" ) == false ) {
            throw new MessagingException( "Invalid email address: " + toAddress );
        }
        if ( attachment == null || false == attachment.isFile() ) {
            throw new MessagingException( "Attachment file missing: " + attachment );
        }
        String filename = StringUtils.defaultIfBlank( attachmentFilename, attachment.getName() );
        Message message = createMessageWithEmail(
                createEmailWithAttachment( toAddress, toName, null, subject, bodyHtml, attachment, filename ) );
        message = connectAsClient().users().messages().send( GMAIL_USER, message ).execute();
        LOGGER.info( "Sent message with attachment {} — {} : {}", filename, message.getId(),
                message.toPrettyString() );
    }

    /**
     * Sends an email from the current email address.
     *
     * @param toAddress email address of the receiver
     * @param toName (optional) name for destination address
     * @param subject subject of the email
     * @param bodyText body text of the email
     * @param bodyTransformFn function to apply to body text
     * @throws IOException on send error
     * @throws MessagingException on message creation exception
     */
    public void sendEmail( String toAddress, String toName, String subject, String bodyText, Function<String, String> bodyTransformFn ) throws MessagingException, IOException {
        sendEmail( toAddress, toName, subject, bodyTransformFn.apply( bodyText ) );
    }

    /**
     * Sends an email from the current email address including a CC to self.
     * 
     * @param toAddress email address of the receiver
     * @param toName (optional) name for destination address
     * @param subject subject of the email
     * @param bodyText body text of the email
     * @throws IOException on send error
     * @throws MessagingException on message creation exception
     */
    public synchronized void sendEmailCcSelf( String toAddress, String toName, String subject, String bodyText )
            throws MessagingException, IOException {
        Gmail gmail = connectAsClient();
        Profile p = gmail.users().getProfile( GMAIL_USER ).execute();
        Message message = createMessageWithEmail( createEmail( toAddress, toName, p.getEmailAddress(), subject, bodyText ) );
        message = gmail.users().messages().send( GMAIL_USER, message ).execute();
        LOGGER.info( "Sent message " + message.getId() + ": " + message.toPrettyString() );
    }

    /**
     * Sends an email from the current email address to the current email address.
     * 
     * @param subject subject of the email
     * @param bodyText body text of the email
     * @throws IOException on send error
     * @throws MessagingException on message creation exception
     */
    public synchronized void sendEmailToSelf( String subject, String bodyText ) throws MessagingException, IOException {
        Gmail gmail = connectAsClient();
        Profile p = gmail.users().getProfile( GMAIL_USER ).execute();
        Message message = createMessageWithEmail( createEmail( p.getEmailAddress(), "Reception", null, subject, bodyText ) );
        message = gmail.users().messages().send( GMAIL_USER, message ).execute();
        LOGGER.info( "Sent message " + message.getId() + ": " + message.toPrettyString() );
    }

    /**
     * Sends an HTML email to one or more recipients, with optional CC recipients, from the reception address.
     *
     * @param toAddresses recipient addresses (at least one)
     * @param ccAddresses (optional) CC addresses
     * @param subject subject of the email
     * @param bodyHtml HTML body
     * @throws IOException on send error
     * @throws MessagingException on message creation exception
     */
    public synchronized void sendHtmlEmailToWithCc( List<String> toAddresses, List<String> ccAddresses, String subject,
            String bodyHtml ) throws MessagingException, IOException {
        if ( toAddresses == null || toAddresses.isEmpty() ) {
            throw new MessagingException( "No recipients given" );
        }
        Session session = Session.getDefaultInstance( new Properties(), null );
        MimeMessage email = new MimeMessage( session );
        email.setFrom( new InternetAddress( gmailSendAddress, gmailSendName ) );
        email.addRecipients( javax.mail.Message.RecipientType.TO, InternetAddress.parse( String.join( ",", toAddresses ) ) );
        if ( ccAddresses != null && false == ccAddresses.isEmpty() ) {
            email.addRecipients( javax.mail.Message.RecipientType.CC, InternetAddress.parse( String.join( ",", ccAddresses ) ) );
        }
        email.setSubject( subject );
        email.setContent( bodyHtml, "text/html; charset=utf-8" );
        Message message = createMessageWithEmail( email );
        message = connectAsClient().users().messages().send( GMAIL_USER, message ).execute();
        LOGGER.info( "Sent HTML message to {} cc {} : {}", toAddresses, ccAddresses, message.getId() );
    }

    /**
     * Create a MimeMessage using the parameters provided.
     *
     * @param toAddress email address of the receiver
     * @param toName (optional) name for destination address
     * @param ccAddress (optional) CC email address
     * @param subject subject of the email
     * @param bodyText body text of the email
     * @return the MimeMessage to be used to send email
     * @throws MessagingException
     * @throws UnsupportedEncodingException address unparseable 
     */
    private MimeMessage createEmail( String toAddress, String toName, String ccAddress, String subject, String bodyText ) throws MessagingException, UnsupportedEncodingException {
        Properties props = new Properties();
        Session session = Session.getDefaultInstance( props, null );
        MimeMessage email = new MimeMessage( session );

        email.setFrom( new InternetAddress( gmailSendAddress, gmailSendName ) );
        InternetAddress emailDest = StringUtils.isBlank( toName ) ? 
                new InternetAddress( toAddress ) : new InternetAddress( toAddress, toName );
        email.addRecipient( javax.mail.Message.RecipientType.TO, emailDest );
        if ( StringUtils.isNotBlank( ccAddress ) ) {
            email.addRecipient( javax.mail.Message.RecipientType.CC, new InternetAddress( ccAddress ) );
        }
        email.setSubject( subject );
        email.setContent( bodyText, "text/html; charset=utf-8" );
        return email;
    }

    private MimeMessage createEmailWithAttachment( String toAddress, String toName, String ccAddress,
            String subject, String bodyHtml, File attachment, String attachmentFilename )
            throws MessagingException, UnsupportedEncodingException {
        Properties props = new Properties();
        Session session = Session.getDefaultInstance( props, null );
        MimeMessage email = new MimeMessage( session );

        email.setFrom( new InternetAddress( gmailSendAddress, gmailSendName ) );
        InternetAddress emailDest = StringUtils.isBlank( toName )
                ? new InternetAddress( toAddress )
                : new InternetAddress( toAddress, toName );
        email.addRecipient( javax.mail.Message.RecipientType.TO, emailDest );
        if ( StringUtils.isNotBlank( ccAddress ) ) {
            email.addRecipient( javax.mail.Message.RecipientType.CC, new InternetAddress( ccAddress ) );
        }
        email.setSubject( subject );

        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent( bodyHtml, "text/html; charset=utf-8" );

        MimeBodyPart filePart = new MimeBodyPart();
        filePart.setDataHandler( new DataHandler( new FileDataSource( attachment ) ) );
        filePart.setFileName( attachmentFilename );

        MimeMultipart multipart = new MimeMultipart( "mixed" );
        multipart.addBodyPart( htmlPart );
        multipart.addBodyPart( filePart );
        email.setContent( multipart );
        return email;
    }

    /**
     * Create a message from an email.
     *
     * @param emailContent Email to be set to raw of message
     * @return a message containing a base64url encoded email
     * @throws IOException
     * @throws MessagingException
     */
    public Message createMessageWithEmail( MimeMessage emailContent )
            throws MessagingException, IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        emailContent.writeTo( buffer );
        byte[] bytes = buffer.toByteArray();
        String encodedEmail = Base64.encodeBase64URLSafeString( bytes );
        Message message = new Message();
        message.setRaw( encodedEmail );
        return message;
    }

    /** Max characters returned for a message body in {@link #searchMessages}. */
    public static final int SEARCH_BODY_MAX_CHARS = 8000;

    /** Hard cap for {@link #searchMessages} maxResults. */
    public static final int SEARCH_MAX_RESULTS = 100;

    /**
     * Search the mailbox with a Gmail {@code q} string, or fetch a single message by id.
     *
     * @param q Gmail search query (ignored when {@code messageId} is set; may be blank only then)
     * @param maxResults number of messages to return (clamped 1..{@link #SEARCH_MAX_RESULTS})
     * @param includeBody when true, include truncated plain/HTML body
     * @param messageId optional Gmail message id to fetch a single message
     * @return non-null list (possibly empty)
     * @throws IOException on Gmail API failure
     */
    public List<GmailMessageDto> searchMessages( String q, int maxResults, boolean includeBody, String messageId )
            throws IOException {
        Gmail service = connectAsClient();
        int limit = Math.max( 1, Math.min( maxResults, SEARCH_MAX_RESULTS ) );
        List<GmailMessageDto> results = new ArrayList<>();

        if ( StringUtils.isNotBlank( messageId ) ) {
            Message full = service.users().messages().get( GMAIL_USER, messageId.trim() )
                    .setFormat( "full" )
                    .execute();
            results.add( toSearchDto( full, includeBody ) );
            return results;
        }

        ListMessagesResponse listResponse = service.users().messages()
                .list( GMAIL_USER )
                .setQ( q )
                .setMaxResults( (long) limit )
                .execute();
        List<Message> messages = listResponse.getMessages();
        if ( messages == null || messages.isEmpty() ) {
            return results;
        }
        for ( Message ref : messages ) {
            // full format: headers + attachment filenames; body only copied when includeBody
            Message full = service.users().messages().get( GMAIL_USER, ref.getId() )
                    .setFormat( "full" )
                    .execute();
            results.add( toSearchDto( full, includeBody ) );
        }
        return results;
    }

    private GmailMessageDto toSearchDto( Message message, boolean includeBody ) {
        GmailMessageDto dto = new GmailMessageDto();
        dto.setId( message.getId() );
        dto.setThreadId( message.getThreadId() );
        dto.setSnippet( message.getSnippet() );
        dto.setLabelIds( message.getLabelIds() );
        dto.setFrom( headerValue( message, "From" ) );
        dto.setTo( headerValue( message, "To" ) );
        dto.setSubject( headerValue( message, "Subject" ) );
        dto.setDate( headerValue( message, "Date" ) );
        dto.setAttachmentNames( attachmentFilenames( message ) );
        if ( includeBody ) {
            String body = extractMessageBody( message );
            if ( body != null && body.length() > SEARCH_BODY_MAX_CHARS ) {
                body = body.substring( 0, SEARCH_BODY_MAX_CHARS ) + "…[truncated]";
            }
            dto.setBody( body );
        }
        return dto;
    }

    private static String headerValue( Message message, String name ) {
        if ( message.getPayload() == null || message.getPayload().getHeaders() == null ) {
            return null;
        }
        for ( MessagePartHeader header : message.getPayload().getHeaders() ) {
            if ( name.equalsIgnoreCase( header.getName() ) ) {
                return header.getValue();
            }
        }
        return null;
    }

    private static List<String> attachmentFilenames( Message message ) {
        if ( message.getPayload() == null ) {
            return Collections.emptyList();
        }
        Set<String> names = new LinkedHashSet<>();
        collectAttachmentFilenames( message.getPayload(), names );
        return names.isEmpty() ? Collections.emptyList() : new ArrayList<>( names );
    }

    private static void collectAttachmentFilenames( MessagePart part, Set<String> names ) {
        if ( part == null ) {
            return;
        }
        if ( StringUtils.isNotBlank( part.getFilename() ) ) {
            names.add( part.getFilename() );
        }
        if ( part.getParts() != null ) {
            for ( MessagePart child : part.getParts() ) {
                collectAttachmentFilenames( child, names );
            }
        }
    }

    /**
     * Returns the message body for the given message ID.
     *  
     * @param gmail the connected Gmail client
     * @param messageId the unique message ID to retrieve
     * @param bookingRef BDC reference number (for exception message)
     * @return the non-null decoded message body 
     * @throws IOException on I/O error or if message body not found
     */
    private String fetchMessageBody( Gmail gmail, String messageId, String bookingRef ) throws IOException {
        String messageBody = fetchMessageBody( gmail, messageId );
        if ( messageBody == null ) {
            throw new EmptyResultDataAccessException( "No messages body found for BDC " + bookingRef, 1 );
        }
        return messageBody;
    }

    /**
     * Fetches the full (untruncated) message body for a Gmail message id.
     *
     * @param messageId Gmail message id
     * @return decoded body or null if not found
     * @throws IOException on Gmail API failure
     */
    public String fetchFullMessageBody( String messageId ) throws IOException {
        if ( StringUtils.isBlank( messageId ) ) {
            throw new IllegalArgumentException( "messageId is required" );
        }
        return fetchMessageBody( connectAsClient(), messageId.trim() );
    }

    /**
     * Returns the message body for the given message ID.
     * 
     * @param gmail the connected Gmail client
     * @param messageId the unique message ID to retrieve
     * @return the decoded message body or null if not found
     * @throws IOException on I/O error
     */
    private String fetchMessageBody( Gmail gmail, String messageId ) throws IOException {
        Message fullMessage = gmail.users().messages().get( GMAIL_USER, messageId ).setFormat( "full" ).execute();
        LOGGER.debug( fullMessage.toPrettyString() );
        return extractMessageBody( fullMessage );
    }

    /**
     * Returns the decoded body from an already-fetched full Gmail message.
     *
     * @param fullMessage message retrieved with format=full
     * @return decoded body or null if not found
     */
    private String extractMessageBody( Message fullMessage ) {
        // return the first message part with a non-empty body
        // with a mime-type of text/plain or text/html
        if ( fullMessage.getPayload() != null && fullMessage.getPayload().getBody() != null
                && fullMessage.getPayload().getBody().getData() != null ) {
            return webSafeBase64Decode( fullMessage.getPayload().getBody().getData() );
        }
        if ( fullMessage.getPayload() != null && fullMessage.getPayload().getParts() != null ) {
            for ( MessagePart part : fullMessage.getPayload().getParts() ) {
                if ( part.getParts() != null ) {
                    for ( MessagePart innerPart : part.getParts() ) {
                        if ( innerPart.getBody() != null
                                && ( "text/plain".equals( innerPart.getMimeType() )
                                        || "text/html".equals( innerPart.getMimeType() ) ) ) {
                            return webSafeBase64Decode( innerPart.getBody().getData() );
                        }
                    }
                }
                else if ( part.getBody() != null
                        && ( "text/plain".equals( part.getMimeType() )
                                || "text/html".equals( part.getMimeType() ) ) ) {
                    return webSafeBase64Decode( part.getBody().getData() );
                }
            }
        }
        return null;
    }

    /**
     * Returns the content of the first matched group within the given text.
     * 
     * @param regex regex containing at least one matching group
     * @param contentToSearch the content to apply search to
     * @return the matched group
     * @throws EmptyResultDataAccessException if no match found
     */
    private String findAndReturn( String regex, String contentToSearch ) throws EmptyResultDataAccessException {
        Matcher m = Pattern.compile( regex, Pattern.MULTILINE ).matcher( contentToSearch );
        if ( m.find() ) {
            return m.group( 1 );
        }
        throw new EmptyResultDataAccessException( "Content not found for " + regex, 1 );
    }

    /**
     * Decodes a base-64 decoded string.
     * 
     * @param input base-64 string
     * @return non-null decoded string
     */
    private static String webSafeBase64Decode(String input) {
        // need to convert some characters first
        // http://stackoverflow.com/questions/24812139/base64-decoding-of-mime-email-not-working-gmail-api
        return input == null ? null : 
            new String( java.util.Base64.getDecoder().decode( input.replace( '-', '+' ).replace( '_', '/' ) ) );
    }

    /**
     * Returns the data store factory used to store user credentials for this application.
     * 
     * @param directory directory holding credentials
     * @return non-null directory name
     * @throws IOException on initialisation error
     */
    public DataStoreFactory getCredentialsDataStoreFactory( String directory ) throws IOException {
        File dir = new File( directory );
        if( false == dir.exists() || false == dir.isDirectory() ) {
            throw new UnrecoverableFault( "Directory " + directory + " does not exist!" );
        }
        return new FileDataStoreFactory( dir );
    }

    /**
     * Returns the client secrets object used to access Gmail services.
     * 
     * @return non-null secrets
     * @throws IOException on initialisation error
     */
    public GoogleClientSecrets getGmailClientSecret() throws IOException {
        // Load client secrets.
        File file = new File( oauthClientIdFile );
        if( !file.exists() ) {
            throw new FileNotFoundException( "Unable to find OAuth client id file: " + oauthClientIdFile );
        }
        return GoogleClientSecrets.load( JSON_FACTORY, new InputStreamReader( new FileInputStream( file ) ) );
    }
}