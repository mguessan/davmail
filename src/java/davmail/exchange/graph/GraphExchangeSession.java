/*
 * DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
 * Copyright (C) 2010  Mickael Guessant
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */

package davmail.exchange.graph;

import davmail.BundleMessage;
import davmail.Settings;
import davmail.exception.DavMailException;
import davmail.exception.HttpBadRequestException;
import davmail.exception.HttpForbiddenException;
import davmail.exception.HttpMethodNotAllowedException;
import davmail.exception.HttpNotFoundException;
import davmail.exception.HttpPreconditionFailedException;
import davmail.exception.HttpServerErrorException;
import davmail.exception.HttpTokenExpiredException;
import davmail.exchange.ExchangeSession;
import davmail.exchange.VCalendar;
import davmail.exchange.VObject;
import davmail.exchange.VProperty;
import davmail.exchange.auth.O365Token;
import davmail.http.HttpClientAdapter;
import davmail.http.URIUtil;
import davmail.ui.NotificationDialog;
import davmail.ui.tray.DavGatewayTray;
import davmail.util.DateUtil;
import davmail.util.IOUtil;
import davmail.util.StringUtil;
import org.apache.http.Header;
import org.apache.http.HttpStatus;
import org.apache.http.client.HttpResponseException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPatch;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpRequestBase;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.htmlcleaner.BaseToken;
import org.htmlcleaner.ContentNode;
import org.htmlcleaner.HtmlCleaner;
import org.htmlcleaner.TagNode;

import javax.mail.MessagingException;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.mail.internet.MimePart;
import javax.mail.internet.MimeUtility;
import javax.mail.util.SharedByteArrayInputStream;
import javax.net.ssl.SSLException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Implement ExchangeSession based on Microsoft Graph
 */
public class GraphExchangeSession extends ExchangeSession {

    protected static final int PAGE_SIZE = 500;

    static final Map<String, String> statusToBusyStatusMap = new HashMap<>();

    static {
        statusToBusyStatusMap.put("TENTATIVE", "Tentative");
        statusToBusyStatusMap.put("CONFIRMED", "Busy");
        // Unable to map CANCELLED: cancelled events are directly deleted on Exchange
    }

    protected Map<String, String> urlcompnameToIdMap = new ConcurrentHashMap<>();

    /**
     * Extend message list to support delta sync
     */
    protected static class MessageList extends ExchangeSession.MessageList {
        String deltaLink;
    }

    private final ConcurrentHashMap<String, ReentrantLock> messagesLockMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ExchangeSession.MessageList> messagesListMap = new ConcurrentHashMap<>();


    /**
     * Graph folder is identified by mailbox and id
     */
    protected class Folder extends ExchangeSession.Folder {
        public FolderId folderId;
        protected String specialFlag = "";

        protected boolean isDefaultCalendar = false;

        protected void setSpecialFlag(String specialFlag) {
            this.specialFlag = "\\" + specialFlag + " ";
        }

        /**
         * Get IMAP folder flags.
         *
         * @return folder flags in IMAP format
         */
        @Override
        public String getFlags() {
            if (noInferiors) {
                return specialFlag + "\\NoInferiors";
            } else if (hasChildren) {
                return specialFlag + "\\HasChildren";
            } else {
                return specialFlag + "\\HasNoChildren";
            }
        }

        @Override
        public void loadMessages() throws IOException {
            // init lock if not exist
            ReentrantLock lock = messagesLockMap.computeIfAbsent(folderId.id, k -> new ReentrantLock());

            // Attempt to acquire the lock within the timeout window
            try {
                LOGGER.debug("Acquire lock on folder " + folderPath);
                if (lock.tryLock(5, TimeUnit.MINUTES)) {
                    try {
                        // get message list from map
                        if (messagesListMap.containsKey(folderId.id)) {
                            messages = messagesListMap.get(folderId.id);
                            // update using delta sync
                            try {
                                updateMessageList(folderId, (MessageList) messages);
                            } catch (IOException e) {
                                // any failure: discard cached list and fallback to full reload
                                LOGGER.info("Delta sync update failed for folder " + folderPath, e);
                                messagesListMap.remove(folderId.id);
                                messages = null;
                            }
                        }
                        if (messages == null) {
                            messages = GraphExchangeSession.this.searchMessages(folderPath);
                            // store in map if delta sync is active
                            if (((MessageList) messages).deltaLink != null) {
                                messagesListMap.put(folderId.id, messages);
                            }
                        }

                        // populate permanentUrlToImapUidMap so live search results are mapped back to stable cached uids
                        fixUids(messages);

                        // refresh folder level attributes before releasing lock
                        computeAttributes();
                    } finally {
                        lock.unlock(); // Always unlock inside finally
                    }
                } else {
                    throw new IOException("Timeout waiting for lock on folder " + folderPath);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for lock on folder " + folderPath, e);
            }

        }

        @Override
        public void refreshMessages() throws IOException {
            loadMessages();
        }

    }

    protected class Event extends ExchangeSession.Event {

        public FolderId folderId;

        public String id;

        protected GraphObject graphObject;

        public Event(String folderPath, FolderId folderId, GraphObject graphObject) {
            this.folderPath = folderPath;
            this.folderId = folderId;

            id = graphObject.optString("id");
            etag = graphObject.optString("changeKey");

            if (FolderId.IPF_TASK.equals(graphObject.optString("objecttype"))) {
                // replace folder on task items requested as part of the default calendar
                try {
                    this.folderId = getFolderId(TASKS);
                } catch (IOException e) {
                    LOGGER.warn("Unable to replace folder with tasks", e);
                }
                displayName = graphObject.optString("summary");
                subject = graphObject.optString("summary");

                // prefer id as itemName, insert prefix
                itemName = "TODO."+StringUtil.base64ToUrl(id) + ".EML";
            } else {
                displayName = graphObject.optString("subject");
                subject = graphObject.optString("subject");
                // prefer id as itemName
                itemName = StringUtil.base64ToUrl(id) + ".EML";
            }

            this.graphObject = graphObject;


        }

        public Event(String folderPath, String itemName, String contentClass, String itemBody, String etag, String noneMatch) throws IOException {
            super(folderPath, itemName, contentClass, itemBody, etag, noneMatch);
            folderId = getFolderId(folderPath);
        }

        public Event(FolderId folderId, byte[] content) throws IOException {
            vCalendar = new VCalendar(content, email, getVTimezone());
            this.folderId = folderId;
        }

        @Override
        public byte[] getEventContent() throws IOException {
            byte[] content;
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Get event: " + itemName);
            }
            try {
                if (vCalendar != null) {
                    return vCalendar.toString().getBytes(StandardCharsets.UTF_8);
                } else if (folderId.isTask()) {
                    VCalendar localVCalendar = new VCalendar();
                    localVCalendar.setPropertyValue("VERSION", "2.0");
                    VObject vTodo = new VObject();
                    vTodo.type = "VTODO";
                    localVCalendar.setTimezone(getVTimezone());
                    vTodo.setPropertyValue("LAST-MODIFIED", graphObject.optString("lastModifiedDateTime"));
                    vTodo.setPropertyValue("CREATED", graphObject.optString("createdDateTime"));
                    // use item id as uid
                    vTodo.setPropertyValue("UID", graphObject.optString("id"));
                    vTodo.setPropertyValue("SUMMARY", graphObject.optString("summary"));

                    vTodo.addProperty(convertBodyToVproperty(graphObject));

                    vTodo.setPropertyValue("PRIORITY", graphObject.getTaskPriority());
                    // not supported over graph
                    //vTodo.setPropertyValue("PERCENT-COMPLETE", );
                    vTodo.setPropertyValue("STATUS", graphObject.getVTodoStatusFromTask());

                    String taskDueDate = convertDateTimeTimeZoneToTaskDate(graphObject.optDateTimeTimeZone("dueDateTime"));
                    String taskStartDate = convertDateTimeTimeZoneToTaskDate(graphObject.optDateTimeTimeZone("startDateTime"));

                    vTodo.setPropertyValue("DUE;VALUE=DATE", taskDueDate);

                    if (taskDueDate != null && taskStartDate != null && taskStartDate.compareTo(taskDueDate) > 0) {
                        LOGGER.warn("Task start date " + taskStartDate + " is after due date " + taskDueDate);
                    } else {
                        vTodo.setPropertyValue("DTSTART;VALUE=DATE", taskStartDate);
                    }

                    vTodo.setPropertyValue("COMPLETED;VALUE=DATE", convertDateTimeTimeZoneToTaskDate(graphObject.optDateTimeTimeZone("completedDateTime")));

                    // To Do reminder is an absolute date time
                    if (graphObject.optBoolean("isReminderOn")) {
                        Date reminderDate = graphObject.optDateTimeTimeZone("reminderDateTime");
                        if (reminderDate != null) {
                            SimpleDateFormat zuluFormat = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.ENGLISH);
                            zuluFormat.setTimeZone(GMT_TIMEZONE);
                            VObject vAlarm = new VObject();
                            vAlarm.type = "VALARM";
                            vAlarm.setPropertyValue("ACTION", "DISPLAY");
                            vAlarm.setPropertyValue("DESCRIPTION", "Reminder");
                            vAlarm.setPropertyValue("TRIGGER;VALUE=DATE-TIME", zuluFormat.format(reminderDate));
                            vTodo.addVObject(vAlarm);
                        }
                    }

                    vTodo.setPropertyValue("CATEGORIES", graphObject.optString("categories"));

                    // experimental recurrence support
                    JSONObject recurrence = graphObject.optJSONObject("recurrence");
                    if (recurrence != null) {
                        vTodo.setPropertyValue("RRULE", convertRecurrenceToRrule(recurrence, null));
                    }

                    localVCalendar.addVObject(vTodo);
                    content = localVCalendar.toString().getBytes(StandardCharsets.UTF_8);
                } else {
                    // with graph API there is no way to directly retrieve the MIME content to access VCALENDAR object
                    // so implementation is based on graph and mapi (extended) properties

                    VCalendar localVCalendar = new VCalendar();
                    localVCalendar.setPropertyValue("VERSION", "2.0");
                    // set email on vcalendar object for shared calendars
                    localVCalendar.setEmail(getCalendarEmail(folderPath));
                    // set timezone based on start date timezone
                    String originalStartTimeZone = graphObject.optString("originalStartTimeZone");
                    if (originalStartTimeZone != null && !"tzone://Microsoft/Custom".equals(originalStartTimeZone)) {
                        localVCalendar.setTimezone(getVTimezone(originalStartTimeZone));
                    } else {
                        localVCalendar.setTimezone(getVTimezone());
                    }
                    localVCalendar.addVObject(buildVEvent(graphObject));

                    handleException(localVCalendar, graphObject);

                    handleRecurrence(localVCalendar, graphObject);

                    content = localVCalendar.toString().getBytes(StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
            return content;
        }

        private void handleException(VCalendar localVCalendar, GraphObject graphObject) throws DavMailException, JSONException {
            JSONArray cancelledOccurrences = graphObject.optJSONArray("cancelledOccurrences");
            if (cancelledOccurrences != null) {
                HashSet<String> exDateValues = new HashSet<>();
                VProperty startDate = localVCalendar.getFirstVevent().getProperty("DTSTART");
                for (int i = 0; i < cancelledOccurrences.length(); i++) {
                    String cancelledOccurrence = null;
                    try {
                        cancelledOccurrence = cancelledOccurrences.getString(i);
                        cancelledOccurrence = cancelledOccurrence.substring(cancelledOccurrence.lastIndexOf('.') + 1);
                        String cancelledDate = convertDateFromExchange(cancelledOccurrence);

                        exDateValues.add(cancelledDate.substring(0, 8) + startDate.getValue().substring(8));

                    } catch (IndexOutOfBoundsException | JSONException e) {
                        LOGGER.warn("Invalid cancelled occurrence: " + cancelledOccurrence);
                    }
                }
                // add EXDATE values in a single property, will be converted back to multiple lines by fixICS
                VProperty exDate = new VProperty("EXDATE", StringUtil.join(exDateValues, ","));
                exDate.setParam("TZID", startDate.getParamValue("TZID"));
                localVCalendar.addFirstVeventProperty(exDate);
            }

            JSONArray exceptionOccurrences = graphObject.optJSONArray("exceptionOccurrences");
            if (exceptionOccurrences != null) {
                for (int i = 0; i < exceptionOccurrences.length(); i++) {
                    GraphObject exceptionOccurrence = new GraphObject(exceptionOccurrences.optJSONObject(i)
                            // need to override uid, iCalUid is different for each occurrence on server
                            .put("iCalUId", graphObject.getCalendarUid()));
                    VObject vEvent = buildVEvent(exceptionOccurrence);
                    vEvent.addProperty(exceptionOccurrence.getRecurrenceId());
                    localVCalendar.addVObject(vEvent);
                }
            }
        }

        private VObject buildVEvent(GraphObject jsonEvent) throws DavMailException, JSONException {
            VObject vEvent = new VObject();
            vEvent.type = "VEVENT";
            vEvent.setPropertyValue("UID", jsonEvent.getCalendarUid());
            vEvent.setPropertyValue("SUMMARY", jsonEvent.optString("subject"));

            vEvent.addProperty(convertBodyToVproperty(jsonEvent));

            vEvent.setPropertyValue("LAST-MODIFIED", jsonEvent.optString("lastModifiedDateTime"));
            // DTSTAMP is PidLidOwnerCriticalChange per MS-OXCICAL, fall back to lastModifiedDateTime
            String dtstamp = jsonEvent.optString("dtstamp");
            if (dtstamp == null) {
                dtstamp = jsonEvent.optString("lastModifiedDateTime");
            }
            vEvent.setPropertyValue("DTSTAMP", dtstamp);

            // retrieve original start timezone to restore original timezone on recurring events across DST
            String originalStartTimeZone = jsonEvent.optString("originalStartTimeZone");
            vEvent.addProperty(convertDateTimeTimeZoneToVproperty("DTSTART", jsonEvent.optJSONObject("start"), DateUtil.getExchangeTimeZone(originalStartTimeZone)));
            vEvent.addProperty(convertDateTimeTimeZoneToVproperty("DTEND", jsonEvent.optJSONObject("end"), DateUtil.getExchangeTimeZone(originalStartTimeZone)));

            vEvent.setPropertyValue("LOCATION", jsonEvent.optSectionString("location", "displayName"));
            vEvent.setPropertyValue("CATEGORIES", jsonEvent.optString("categories"));

            vEvent.setPropertyValue("CLASS", convertClassFromExchange(jsonEvent.optString("class")));

            if (jsonEvent.optBoolean("isCancelled")) {
                vEvent.setPropertyValue("STATUS", "CANCELLED");
            }

            // custom microsoft properties
            String showAs = jsonEvent.optString("showAs");
            if (showAs != null) {
                vEvent.setPropertyValue("X-MICROSOFT-CDO-BUSYSTATUS", showAs.toUpperCase());
            }
            String isAllDay = jsonEvent.optString("isAllDay");
            if (isAllDay != null) {
                vEvent.setPropertyValue("X-MICROSOFT-CDO-ALLDAYEVENT", isAllDay.toUpperCase());
            }
            String responseRequested = jsonEvent.optString("responseRequested");
            if (responseRequested != null) {
                vEvent.setPropertyValue("X-MICROSOFT-ISRESPONSEREQUESTED", responseRequested.toUpperCase());
            }

            if (jsonEvent.optBoolean("isReminderOn")) {
                VObject vAlarm = new VObject();
                vAlarm.type = "VALARM";
                vAlarm.addPropertyValue("ACTION", "DISPLAY");
                int reminderMinutesBeforeStart = jsonEvent.optInt("reminderMinutesBeforeStart");
                if (reminderMinutesBeforeStart > 0) {
                    vAlarm.addPropertyValue("TRIGGER", "-PT" + reminderMinutesBeforeStart + "M");
                }
                vEvent.addVObject(vAlarm);
            }

            vEvent.setPropertyValue("X-MOZ-SEND-INVITATIONS", jsonEvent.optString("xmozsendinvitations"));
            vEvent.setPropertyValue("X-MOZ-LASTACK", jsonEvent.optString("xmozlastack"));
            vEvent.setPropertyValue("X-MOZ-SNOOZE-TIME", jsonEvent.optString("xmozsnoozetime"));

            vEvent.setPropertyValue("X-MICROSOFT-DISALLOW-COUNTER", jsonEvent.optBoolean("allowNewTimeProposals") ? "FALSE" : "TRUE");

            String joinUrl = jsonEvent.optSectionString("onlineMeeting", "joinUrl");
            if (joinUrl != null) {
                vEvent.setPropertyValue("X-MICROSOFT-SKYPETEAMSMEETINGURL", joinUrl);
            }

            setAttendees(vEvent, jsonEvent);

            return vEvent;
        }

        private void handleRecurrence(VCalendar localVCalendar, GraphObject graphObject) throws JSONException, DavMailException {
            JSONObject recurrence = graphObject.optJSONObject("recurrence");
            if (recurrence != null) {
                VProperty dtStart = localVCalendar.getFirstVevent().getProperty("DTSTART");
                localVCalendar.addFirstVeventProperty(new VProperty("RRULE", convertRecurrenceToRrule(recurrence, dtStart)));
            }
        }

        private String convertRecurrenceToRrule(JSONObject recurrence, VProperty dtStart) throws JSONException, DavMailException {
            StringBuilder rruleValue = new StringBuilder();
            JSONObject pattern = recurrence.getJSONObject("pattern");
            JSONObject range = recurrence.getJSONObject("range");
            // daily, weekly, absoluteMonthly, relativeMonthly, absoluteYearly, relativeYearly
            String patternType = pattern.getString("type");
            int interval = pattern.getInt("interval");
            //  first, second, third, fourth, last
            String index = pattern.optString("index", null);
            // convert index
            if ("first".equals(index)) {
                index = "1";
            } else if ("second".equals(index)) {
                index = "2";
            } else if ("third".equals(index)) {
                index = "3";
            } else if ("fourth".equals(index)) {
                index = "4";
            } else if ("last".equals(index)) {
                index = "-1";
            }
            // The month in which the event occurs
            String month = pattern.getString("month");
            if ("0".equals(month)) {
                month = null;
            }
            // The first day of the week
            String firstDayOfWeek = pattern.getString("firstDayOfWeek");
            // The day of the month on which the event occurs
            String dayOfMonth = pattern.getString("dayOfMonth");
            if ("0".equals(dayOfMonth)) {
                dayOfMonth = null;
            }
            // A collection of the days of the week on which the event occurs
            JSONArray daysOfWeek = pattern.optJSONArray("daysOfWeek");
            String rangeType = range.getString("type");

            rruleValue.append("FREQ=");
            if (patternType.startsWith("absolute") || patternType.startsWith("relative")) {
                rruleValue.append(patternType.substring(8).toUpperCase());
            } else {
                rruleValue.append(patternType.toUpperCase());
            }
            if (rangeType.equals("endDate")) {
                String endDate = buildUntilDate(range.getString("endDate"), dtStart);
                rruleValue.append(";UNTIL=").append(endDate);
            } else if (rangeType.equals("numbered")) {
                int numberOfOccurrences = range.getInt("numberOfOccurrences");
                rruleValue.append(";COUNT=").append(numberOfOccurrences);
            } // noEnd is third option
            if (interval > 0) {
                rruleValue.append(";INTERVAL=").append(interval);
            }
            if (dayOfMonth != null && !dayOfMonth.isEmpty()) {
                rruleValue.append(";BYMONTHDAY=").append(dayOfMonth);
            }
            if (month != null && !month.isEmpty()) {
                rruleValue.append(";BYMONTH=").append(month);
            }
            if (daysOfWeek != null && daysOfWeek.length() > 0) {
                ArrayList<String> days = new ArrayList<>();
                for (int i = 0; i < daysOfWeek.length(); i++) {
                    StringBuilder byDay = new StringBuilder();
                    if (index != null && !"weekly".equals(patternType)) {
                        byDay.append(index);
                    }
                    byDay.append(daysOfWeek.getString(i).substring(0, 2).toUpperCase());
                    days.add(byDay.toString());
                }
                rruleValue.append(";BYDAY=").append(String.join(",", days));
            }
            // handle other frequencies
            if ("weekly".equals(patternType) && firstDayOfWeek.length() >= 2) {
                rruleValue.append(";WKST=").append(firstDayOfWeek.substring(0, 2).toUpperCase());
            }
            return rruleValue.toString();
        }

        /**
         * Build RRULE UNTIL value from graph recurrence range end date.
         * Graph end date has no time part, use the local start time in the event timezone.
         * @param date recurrence range end date (yyyy-MM-dd)
         * @param dtStart event DTSTART property with TZID param (series timezone), null for tasks
         * @return UNTIL value in UTC, or date only for tasks
         * @throws DavMailException on error
         */
        private String buildUntilDate(String date, VProperty dtStart) throws DavMailException {
            String result = null;
            if (date != null && date.length() == 10 && dtStart == null) {
                // task: date only UNTIL
                result = DateUtil.convertDate(date, "yyyy-MM-dd", DateUtil.UTC, "yyyyMMdd", DateUtil.UTC);
            } else if (date != null && date.length() == 10) {
                // Use DTSTART value (already converted to series timezone) to get local time and TZID
                // Combine graph end date (yyyy-MM-dd) with DTSTART local time (THHmmss) and convert to UTC
                String untilDateTime = date + dtStart.getValue().substring(8);
                result = DateUtil.convertDate(untilDateTime, "yyyy-MM-dd'T'HHmmss", DateUtil.getTimeZone(dtStart.getParamValue("TZID")),
                        "yyyyMMdd'T'HHmmss'Z'", DateUtil.UTC);
            }
            return result;
        }

        private String convertOriginalStartDate(String originalStart) throws DavMailException {
            String result = originalStart;
            // originalStart is in ISO8601 format, convert if not already zulu
            if (originalStart != null && !originalStart.endsWith("Z")) {
                result = DateUtil.convertISO8601ToZulu(originalStart);
            }
            return result;
        }


        private void setAttendees(VObject vEvent, GraphObject jsonEvent) throws JSONException {
            // handle organizer
            JSONObject organizer = jsonEvent.optJSONObject("organizer");
            if (organizer != null) {
                vEvent.addProperty(convertEmailAddressToVproperty("ORGANIZER", organizer.optJSONObject("emailAddress")));
            }

            // On an attendee copy, the calendar owner's own response is the event responseStatus,
            // the attendees collection does not reliably hold it
            String myResponse = getMyResponse(jsonEvent);
            String ownerEmail = folderId.getMailboxName();

            JSONArray attendees = jsonEvent.optJSONArray("attendees");
            if (attendees != null) {
                for (int i = 0; i < attendees.length(); i++) {
                    JSONObject attendee = attendees.getJSONObject(i);
                    JSONObject emailAddress = attendee.getJSONObject("emailAddress");
                    VProperty attendeeProperty = convertEmailAddressToVproperty("ATTENDEE", emailAddress);

                    // The response type. Possible values are: none, organizer, tentativelyAccepted, accepted, declined, notResponded.
                    String responseType = attendee.getJSONObject("status").optString("response");
                    if (myResponse != null && ownerEmail != null && ownerEmail.equalsIgnoreCase(emailAddress.optString("address"))) {
                        responseType = myResponse;
                    }
                    attendeeProperty.addParam("PARTSTAT", responseTypeToPartstat(responseType));

                    // the attendee type: required, optional, resource.
                    String type = attendee.optString("type");
                    if ("required".equals(type)) {
                        attendeeProperty.addParam("ROLE", "REQ-PARTICIPANT");
                    } else if ("optional".equals(type)) {
                        attendeeProperty.addParam("ROLE", "OPT-PARTICIPANT");
                    } else if ("resource".equals(type)) {
                        // Determine CUTYPE from locations
                        attendeeProperty.addParam("ROLE", "NON-PARTICIPANT");
                        if (isRoom(jsonEvent, emailAddress.optString("address"))) {
                            attendeeProperty.addParam("CUTYPE", "ROOM");
                        } else {
                            attendeeProperty.addParam("CUTYPE", "RESOURCE");
                        }
                    }

                    vEvent.addProperty(attendeeProperty);
                }
            }
        }

        /**
         * Get calendar owner response to the event from event responseStatus.
         *
         * @param jsonEvent Graph event object
         * @return response (accepted, tentativelyAccepted, declined, notResponded) or null if not available,
         * or if the owner is the organizer or has not been invited (none, organizer)
         */
        private String getMyResponse(GraphObject jsonEvent) {
            JSONObject responseStatus = jsonEvent.optJSONObject("responseStatus");
            if (responseStatus != null) {
                String response = responseStatus.optString("response", null);
                if (response != null && !response.isEmpty() && !"none".equals(response) && !"organizer".equals(response)) {
                    return response;
                }
            }
            return null;
        }

        /**
         * Check if resource attendee is a room by matching against locations.
         * A resource attendee whose email appears in locations with locationType "conferenceRoom" is a room.
         * @param jsonEvent Graph event object
         * @param address attendee email address
         * @return true if the attendee is a conference room
         */
        private boolean isRoom(GraphObject jsonEvent, String address) {
            if (address == null || address.isEmpty()) {
                return false;
            }
            JSONArray locations = jsonEvent.optJSONArray("locations");
            if (locations != null) {
                for (int i = 0; i < locations.length(); i++) {
                    JSONObject location = locations.optJSONObject(i);
                    if (location != null
                            && "conferenceRoom".equals(location.optString("locationType"))
                            && (address.equalsIgnoreCase(location.optString("uniqueId"))
                            || address.equalsIgnoreCase(location.optString("locationUri")))) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Convert response type to partstat value
         *
         * @param responseType response type
         * @return partstat value
         */
        private String responseTypeToPartstat(String responseType) {
            // The response type. Possible values are: none, organizer, tentativelyAccepted, accepted, declined, notResponded.
            if ("accepted".equals(responseType) || "organizer".equals(responseType)) {
                return "ACCEPTED";
            } else if ("tentativelyAccepted".equals(responseType)) {
                return "TENTATIVE";
            } else if ("declined".equals(responseType)) {
                return "DECLINED";
            } else {
                return "NEEDS-ACTION";
            }
        }

        @Override
        public ItemResult createOrUpdate() throws IOException {
            if (vCalendar.isTodo() && isMainCalendar(folderPath)) {
                // task item, move to tasks folder
                folderId = getFolderId(TASKS);
            }

            String currentItemId = null;
            String currentEtag = null;
            boolean isExistingEvent = false;
            boolean isMeetingResponse = false;
            boolean isMozDismiss = false;

            boolean isOrganizer;
            boolean isMeeting;

            HashMap<String, String> responseStatusUpdates = null;

            JSONObject existingJsonEvent = getEventIfExists(folderId, itemName);
            if (existingJsonEvent == null) {
                // let's try to find event by iCaluid, happens for meeting response when calendar is not synced yet
                existingJsonEvent = getEventByICalUidIfExists(folderId, vCalendar.getFirstVeventPropertyValue("UID"));
            }
            if (existingJsonEvent == null) {
                isMeeting = vCalendar.isMeeting();
                isOrganizer = vCalendar.isOrganizer();
                if (isMeeting && !isOrganizer) {
                    throw new IOException("Detected meeting response, but event does not exist, aborting");
                }
            } else {
                isExistingEvent = true;

                GraphObject currentItem = new GraphObject(existingJsonEvent);
                currentItemId = existingJsonEvent.optString("id", null);
                currentEtag = new GraphObject(existingJsonEvent).optString("changeKey");

                isOrganizer = currentItem.optBoolean("isOrganizer");
                isMeeting = currentItem.optJSONArray("attendees") != null;

                // Check mozilla last ack and snooze
                String newmozlastack = vCalendar.getFirstVeventPropertyValue("X-MOZ-LASTACK");
                String currentmozlastack = currentItem.optString("xmozlastack");
                boolean ismozack = newmozlastack != null && !newmozlastack.equals(currentmozlastack);

                String newmozsnoozetime = vCalendar.getFirstVeventPropertyValue("X-MOZ-SNOOZE-TIME");
                String currentmozsnoozetime = currentItem.optString("xmozsnoozetime");
                boolean ismozsnooze = newmozsnoozetime != null && !newmozsnoozetime.equals(currentmozsnoozetime);

                isMozDismiss = ismozack || ismozsnooze;

                if (isMozDismiss) {
                    LOGGER.debug("Skip attendee status check on dismiss");
                    responseStatusUpdates = new HashMap<>();
                } else {
                    responseStatusUpdates = buildResponseStatusUpdates(existingJsonEvent, vCalendar);
                }

                isMeetingResponse = vCalendar.isMeeting() && !isOrganizer && !responseStatusUpdates.isEmpty();

                LOGGER.debug("Existing item found with etag: " + currentEtag + " client etag: " + etag + " id: " + currentItemId);
            }

            ItemResult itemResult = new ItemResult();
            if (isMeetingResponse || isMozDismiss) {
                LOGGER.debug("Ignore etag check, meeting response or dismiss");
            } else if ("*".equals(noneMatch)) {
                // create requested but already exists
                if (isExistingEvent) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            } else if (etag != null) {
                // update requested, fail if event does not exist or etag mismatch
                if (!isExistingEvent || !etag.equals(currentEtag)) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            }

            VObject vEvent = vCalendar.getFirstVevent();
            GraphObject graphResponse = null;
            try {
                GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder();

                if (isExistingEvent && !responseStatusUpdates.isEmpty()) {
                    // iterate over status updated, should be only one entry
                    for (Map.Entry<String, String> entry : responseStatusUpdates.entrySet()) {
                        String instanceId = entry.getKey();
                        String attendeeStatus = entry.getValue();
                        // trigger meeting response action, there is no way to disable notifications over graph
                        graphResponse = sendMeetingResponse(instanceId, attendeeStatus);
                    }

                } else if (isExistingEvent && isMozDismiss) {
                    graphResponse = mozDismissEvent(currentItemId);
                } else if (folderId.isTask()) {
                    graphResponse = createOrUpdateTask(currentItemId);
                } else if (isExistingEvent && isMeeting && !isOrganizer) {
                    graphResponse = updateMeetingAsAttendee(currentItemId);
                } else {

                    GraphObject newGraphEvent = buildJsonEvent(vEvent);

                    // set client provided itemName in extended property
                    newGraphEvent.put("urlcompname", convertItemNameToEML(itemName));

                    String iCalUId = vEvent.getPropertyValue("UID");

                    // always push UID to calendaruid for persistence
                    if (iCalUId != null && !iCalUId.isEmpty()) {
                        newGraphEvent.put("calendaruid", iCalUId);
                    }
                    // on event creation push UID from event to transactionId too
                    if (!isExistingEvent && iCalUId != null && !iCalUId.isEmpty()) {
                        newGraphEvent.put("transactionId", iCalUId);
                    }

                    // handle reminder configuration
                    newGraphEvent.put("isReminderOn", vCalendar.hasVAlarm());
                    newGraphEvent.put("reminderMinutesBeforeStart", vCalendar.getReminderMinutesBeforeStart());

                    if (vCalendar.isMeeting() && Settings.getBooleanProperty("davmail.caldav.enableOnlineMeeting", true)) {
                        // new meeting, assume we want a Teams event
                        newGraphEvent.put("isOnlineMeeting", true);
                    }
                    String disaLLowCounter = vEvent.getPropertyValue("X-MICROSOFT-DISALLOW-COUNTER");
                    newGraphEvent.put("allowNewTimeProposals", !"TRUE".equals(disaLLowCounter));

                    convertRruleToGraph(newGraphEvent, vEvent.getProperty("RRULE"));

                    // store mozilla invitations option
                    String xMozSendInvitations = vCalendar.getFirstVeventPropertyValue("X-MOZ-SEND-INVITATIONS");
                    if (xMozSendInvitations != null) {
                        newGraphEvent.put("xmozsendinvitations", xMozSendInvitations);
                    }
                    // handle mozilla alarm
                    String xMozLastack = vCalendar.getFirstVeventPropertyValue("X-MOZ-LASTACK");
                    if (xMozLastack != null) {
                        newGraphEvent.put("xmozlastack", xMozLastack);
                    }
                    String xMozSnoozeTime = vCalendar.getFirstVeventPropertyValue("X-MOZ-SNOOZE-TIME");
                    if (xMozSnoozeTime != null) {
                        newGraphEvent.put("xmozsnoozetime", xMozSnoozeTime);
                    }

                    newGraphEvent.put("isAllDay", vCalendar.isCdoAllDay());

                    // showAs: free, tentative, busy, oof, workingElsewhere, unknown
                    String showAs = getShowAs();
                    newGraphEvent.put("showAs", showAs != null ? showAs : "free");

                    if (isExistingEvent) {
                        graphRequestBuilder.setMethod(HttpPatch.METHOD_NAME)
                                .setMailbox(folderId.mailbox)
                                .setObjectType("events")
                                .setObjectId(currentItemId)
                                .setJsonBody(newGraphEvent);
                    } else {
                        graphRequestBuilder.setMethod(HttpPost.METHOD_NAME)
                                .setMailbox(folderId.mailbox)
                                .setObjectType("calendars")
                                .setObjectId(folderId.id)
                                .setChildType("events")
                                .setJsonBody(newGraphEvent);
                    }
                    graphResponse = executeGraphRequest(graphRequestBuilder);

                    // at that point event exists
                    currentItemId = graphResponse.optString("id");
                    if (existingJsonEvent == null) {
                        // new event, take response as reference
                        existingJsonEvent = graphResponse.jsonObject;
                    }

                    // find and delete exdate occurrences
                    List<VProperty> exdateProperty = vEvent.getProperties("EXDATE");
                    if (exdateProperty != null && !exdateProperty.isEmpty()) {
                        for (VProperty exdate : exdateProperty) {
                            String exdateTzid = exdate.getParamValue("TZID");
                            String exDateValue = vCalendar.convertCalendarDateToGraph(exdate.getValue(), exdateTzid);
                            deleteEventOccurrence(currentItemId, exDateValue);
                        }
                    }

                    handleModifiedOccurrences(vCalendar, existingJsonEvent);

                    // need to refresh etag after exception updates
                    graphResponse = executeGraphRequest(new GraphRequestBuilder()
                            .setMethod(HttpGet.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("events")
                            .setObjectId(currentItemId)
                            .setSelect("id"));
                }

                itemResult.status = graphResponse.statusCode;
                if (itemResult.status == HttpStatus.SC_ACCEPTED) {
                    LOGGER.debug("Sent meeting response");
                    itemResult.status = HttpStatus.SC_OK;
                }

                itemResult.etag = graphResponse.optString("changeKey");

                // id is empty on meeting response
                if (graphResponse.optString("id") != null) {
                    // workaround for Thunderbird, keep a cache of itemName to id map
                    urlcompnameToIdMap.put(convertItemNameToEML(itemName), graphResponse.optString("id"));
                }

                itemResult.itemName = itemName; // preserve requested itemName
                itemResult.etag = graphResponse.optString("changeKey");

            } catch (JSONException e) {
                throw new IOException(e);
            }

            return itemResult;
        }

        private HashMap<String, String> buildResponseStatusUpdates(JSONObject existingJsonEvent, VCalendar vCalendar) throws IOException {
            // retrieve all response status values, including on master
            HashMap<String, String> attendeeOccurrenceStatusMap = vCalendar.getAttendeeOccurrenceStatusMap();
            HashMap<String, String> responseStatusUpdates = new HashMap<>();
            String masterEventId = existingJsonEvent.optString("id");

            // Skip meeting response if organizer has not requested a response
            String responseRequested = existingJsonEvent.optString("responseRequested");
            if (Boolean.FALSE.toString().equalsIgnoreCase(responseRequested)) {
                LOGGER.debug("Organizer did not request a response, skipping meeting response");
                return responseStatusUpdates;
            }

            if (!attendeeOccurrenceStatusMap.isEmpty()) {
                for (Map.Entry<String, String> entry : attendeeOccurrenceStatusMap.entrySet()) {
                    String instanceId = entry.getKey();
                    String attendeeStatus = entry.getValue();
                    JSONObject occurrence;
                    if ("master".equals(instanceId)) {
                        occurrence = existingJsonEvent;
                    } else {
                        occurrence = findOccurrence(masterEventId, instanceId);
                    }
                    if (occurrence != null) {
                        String occurrenceId = occurrence.optString("id");
                        JSONObject responseStatus = occurrence.optJSONObject("responseStatus");
                        String currentAttendeeStatus = responseTypeToPartstat(
                                responseStatus != null ? responseStatus.optString("response") : null);
                        if (!attendeeStatus.equals(currentAttendeeStatus)) {
                            LOGGER.debug("Attendee status " + currentAttendeeStatus + " => " + attendeeStatus + " on instance " + instanceId);
                            responseStatusUpdates.put(occurrenceId, attendeeStatus);
                        } else {
                            LOGGER.debug("Attendee status unchanged " + currentAttendeeStatus + " on instance " + instanceId);
                        }
                    } else {
                        LOGGER.debug("Client sent instanceId " + instanceId + " with attendee status " + attendeeStatus + " not found");
                    }
                }
            }
            return responseStatusUpdates;
        }

        /**
         * Get Graph showAs value from the current calendar event.
         *
         * @return showAs value or null if the client did not provide a usable value
         */
        private String getShowAs() {
            return convertShowAs(vCalendar.getFirstVeventPropertyValue("STATUS"),
                    vCalendar.getFirstVeventPropertyValue("X-MICROSOFT-CDO-BUSYSTATUS"));
        }

        /**
         * Update meeting as attendee.
         * Attendees can only update reminder and showAs information, everything else is ignored.
         * showAs is only updated if the client provided a usable value.
         *
         * @param currentItemId target item id
         * @return graph response
         * @throws JSONException on error
         * @throws IOException on error
         */
        private GraphObject updateMeetingAsAttendee(String currentItemId) throws JSONException, IOException {
            LOGGER.debug("Update on existing meeting, not organizer, not a meeting response or dismiss: allow reminder and showAs updates");

            GraphObject attendeeUpdates = new GraphObject()
                    .put("isReminderOn", vCalendar.hasVAlarm())
                    .put("reminderMinutesBeforeStart", vCalendar.getReminderMinutesBeforeStart());

            // do not touch showAs if client does not provide it, e.g. a reminder only change
            String showAs = getShowAs();
            if (showAs != null) {
                attendeeUpdates.put("showAs", showAs);
            }

            GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder().setMethod(HttpPatch.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(currentItemId)
                    .setJsonBody(attendeeUpdates);
            return executeGraphRequest(graphRequestBuilder);
        }

        protected GraphObject createOrUpdateTask(String currentItemId) throws IOException, JSONException {
            GraphObject jsonTask = new GraphObject(buildJsonTask(vCalendar.getFirstVevent()));
            // experimental recurrence support
            convertRruleToGraph(jsonTask, vCalendar.getFirstVevent().getProperty("RRULE"));
            GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder();

            if (currentItemId == null) {
                graphRequestBuilder
                        .setMethod(HttpPost.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("todo/lists")
                        .setObjectId(folderId.id)
                        .setChildType("tasks")
                        .setJsonBody(jsonTask);
            } else {
                graphRequestBuilder
                        .setMethod(HttpPatch.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("todo/lists")
                        .setObjectId(folderId.id)
                        .setChildType("tasks")
                        .setChildId(currentItemId)
                        .setJsonBody(jsonTask);
            }
            GraphObject graphResponse = executeGraphRequest(graphRequestBuilder);
            graphResponse.put("id", "TODO."+graphResponse.optString("id"));
            return graphResponse;
        }

        private GraphObject mozDismissEvent(String currentItemId) throws IOException, JSONException {
            // Thunderbird snooze / dismiss, only update fields, do not call dismissReminder as this removes alarm completely
            String newmozlastack = vCalendar.getFirstVeventPropertyValue("X-MOZ-LASTACK");
            String newmozsnoozetime = vCalendar.getFirstVeventPropertyValue("X-MOZ-SNOOZE-TIME");

            GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder().setMethod(HttpPatch.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(currentItemId)
                    .setJsonBody(new GraphObject()
                            .put("xmozlastack", newmozlastack)
                            .put("xmozsnoozetime", newmozsnoozetime)
                    );

            return executeGraphRequest(graphRequestBuilder);
        }

        protected GraphObject sendMeetingResponse(String occurrenceId, String attendeeStatus) throws IOException {
            // over graph always assume server side calendar management
            String body = null;
            boolean sendResponse = true;
            // This is a meeting response, let user edit notification message
            if (Settings.getBooleanProperty("davmail.caldavEditNotifications")) {
                String vEventSubject = vCalendar.getFirstVeventPropertyValue("SUMMARY");
                if (vEventSubject == null) {
                    vEventSubject = BundleMessage.format("MEETING_REQUEST");
                }

                String notificationSubject = (attendeeStatus != null) ? (BundleMessage.format(attendeeStatus) + vEventSubject) : subject;

                NotificationDialog notificationDialog = new NotificationDialog(notificationSubject, "");
                if (!notificationDialog.getSendNotification()) {
                    LOGGER.debug("Notification canceled by user");
                    sendResponse = false;
                }
                // get description from dialog
                body = notificationDialog.getBody();
            }
            // Prepare request to accept/tentativelyAccept/decline meeting request
            try {
                JSONObject jsonBody = new JSONObject();
                jsonBody.put("sendResponse", sendResponse);
                if (body != null && !body.isEmpty()) {
                    jsonBody.put("comment", body);
                }
                String action = "accept";
                if ("ACCEPTED".equals(attendeeStatus)) {
                    action = "accept";
                } else if ("DECLINED".equals(attendeeStatus)) {
                    action = "decline";
                } else if ("TENTATIVE".equals(attendeeStatus)) {
                    action = "tentativelyAccept";
                }

                LOGGER.debug("Send meeting response: " + action + " for instance " + occurrenceId);
                GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder().setMethod(HttpPost.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("events")
                        .setObjectId(occurrenceId)
                        .setAction(action)
                        .setJsonBody(jsonBody);

                return executeGraphRequest(graphRequestBuilder);
            } catch (JSONException e) {
                throw new IOException(e);
            }

        }

        /**
         * Convert vCalendar rrule to graph format.
         * @param jsonEvent graph json event
         * @param rrule vCalendar rrule
         * @throws JSONException on error
         * @throws DavMailException on error
         */
        private void convertRruleToGraph(GraphObject jsonEvent, VProperty rrule) throws JSONException, DavMailException {
            if (rrule != null) {
                JSONObject start = jsonEvent.optJSONObject("start");
                if (start == null) {
                    // failover for tasks
                    start = jsonEvent.optJSONObject("startDateTime");
                }
                String startDate = start.getString("dateTime").substring(0, 10); // start date in yyyy-MM-dd format
                String startTimeZone = start.optString("timeZone");

                // get information from rrule property
                Map<String, String> rrules = rrule.getValuesAsMap();
                String frequency = rrules.get("FREQ");
                String until = rrules.get("UNTIL");
                String count = rrules.get("COUNT");
                int interval = rrules.containsKey("INTERVAL") ? Integer.parseInt(rrules.get("INTERVAL")) : 1; // default interval is 1
                String byDay = rrules.get("BYDAY");
                String byMonthDay = rrules.get("BYMONTHDAY");
                String byMonth = rrules.get("BYMONTH");
                String wkst = rrules.get("WKST"); // week start day (sunday or monday)

                // build range
                JSONObject range;
                if (until != null) {
                    // endDate recurrenceRange
                    String endDate = convertUntilToEndDate(until, startTimeZone);
                    range = new JSONObject().put("type", "endDate").put("startDate", startDate)
                            .put("endDate", endDate).put("recurrenceTimeZone", startTimeZone);
                } else if (count != null) {
                    // numbered recurrenceRange
                    range = new JSONObject().put("type", "numbered").put("startDate", startDate)
                            .put("numberOfOccurrences", Integer.parseInt(count));
                } else {
                    range = new JSONObject().put("type", "noEnd").put("startDate", startDate).put("endDate", "0001-01-01");
                }

                // build pattern
                JSONObject pattern = new JSONObject().put("interval", interval);

                if ("DAILY".equals(frequency)) {
                    pattern.put("type", "daily").put("dayOfMonth", 0);
                } else if ("WEEKLY".equals(frequency)) {
                    pattern.put("type", "weekly").put("daysOfWeek", byDay != null ? convertByDayToArray(byDay) : new JSONArray().put(DateUtil.getDayOfWeek(startDate)));
                    // firstDayOfWeek is required for weekly patterns in Graph
                    pattern.put("firstDayOfWeek", wkst != null ? convertCaldavDayToGraph(wkst) : "monday");
                } else {
                    int dayOfMonth = byMonthDay != null ? Integer.parseInt(byMonthDay) : Integer.parseInt(startDate.substring(8, 10));
                    if ("MONTHLY".equals(frequency)) {
                        if (byDay != null) {
                            pattern.put("type", "relativeMonthly");
                            setRelativePattern(pattern, byDay);
                        } else {
                            pattern.put("type", "absoluteMonthly");
                            pattern.put("dayOfMonth", dayOfMonth);
                        }
                    } else if ("YEARLY".equals(frequency)) {
                        if (byDay != null) {
                            pattern.put("type", "relativeYearly");
                            setRelativePattern(pattern, byDay);
                        } else {
                            pattern.put("type", "absoluteYearly")
                                    .put("dayOfMonth", dayOfMonth);
                        }
                        if (byMonth != null) {
                            pattern.put("month", Integer.parseInt(byMonth));
                        } else {
                            pattern.put("month", Integer.parseInt(startDate.substring(5, 7)));
                        }
                    }
                }

                jsonEvent.put("recurrence", new JSONObject().put("pattern", pattern).put("range", range));
            }
        }

        private JSONArray convertByDayToArray(String byDay) {
            JSONArray daysOfWeek = new JSONArray();
            for (String day : byDay.split(",")) {
                // strip numeric prefix (e.g. "2MO" -> "MO", "-1FR" -> "FR")
                daysOfWeek.put(convertCaldavDayToGraph(day.replaceAll("^-?\\d+", "")));
            }
            return daysOfWeek;
        }

        private String convertCaldavDayToGraph(String weekDay) {
            switch (weekDay) {
                case "MO":
                    return "monday";
                case "TU":
                    return "tuesday";
                case "WE":
                    return "wednesday";
                case "TH":
                    return "thursday";
                case "FR":
                    return "friday";
                case "SA":
                    return "saturday";
                case "SU":
                    return "sunday";
                default:
                    return weekDay.toLowerCase();
            }
        }

        private void setRelativePattern(JSONObject pattern, String byDay) throws JSONException {
            // extract index from the first BYDAY value (e.g. "2MO" -> index "second", "-1FR" -> index "last")
            String firstDay = byDay.split(",")[0];
            int i = 0;
            while (i < firstDay.length() && (Character.isDigit(firstDay.charAt(i)) || firstDay.charAt(i) == '-')) {
                i++;
            }
            String indexStr = firstDay.substring(0, i);
            if (!indexStr.isEmpty()) {
                pattern.put("index", convertIndex(Integer.parseInt(indexStr)));
            }
            pattern.put("daysOfWeek", convertByDayToArray(byDay));
        }

        private String convertIndex(int index) {
            switch (index) {
                case 2:
                    return "second";
                case 3:
                    return "third";
                case 4:
                    return "fourth";
                case -1:
                    return "last";
                default: // and 1
                    return "first";
            }
        }

        private String convertUntilToEndDate(String until, String timeZone) throws DavMailException {
            String convertTimeZone = timeZone;
            String parseFormat;
            if (until.length() == 8) {
                parseFormat = "yyyyMMdd";
            } else if (until.endsWith("Z")) {
                parseFormat = "yyyyMMdd'T'HHmmss'Z'";
                convertTimeZone = "UTC";
            } else {
                parseFormat = "yyyyMMdd'T'HHmmss";
            }
            return DateUtil.convertDate(until, parseFormat, convertTimeZone, "yyyy-MM-dd", convertTimeZone);
        }

        private void handleModifiedOccurrences(VCalendar vCalendar, JSONObject existingJsonEvent) throws IOException, JSONException {
            for (VObject modifiedOccurrence : vCalendar.getModifiedOccurrences()) {
                VProperty originalDateProperty = modifiedOccurrence.getProperty("RECURRENCE-ID");
                String originalDateZulu;
                try {
                    originalDateZulu = vCalendar.convertCalendarDateToExchangeZulu(originalDateProperty.getValue(), originalDateProperty.getParamValue("TZID"));
                } catch (IOException e) {
                    throw new DavMailException("EXCEPTION_INVALID_DATE", originalDateProperty.getValue());
                }
                LOGGER.debug("Looking for occurrence " + originalDateZulu);
                // try to find modified occurrence in existing event
                JSONArray exceptionOccurrences = existingJsonEvent.optJSONArray("exceptionOccurrences");
                boolean occurrenceFound = false;
                if (exceptionOccurrences != null) {
                    for (int i = 0; i < exceptionOccurrences.length(); i++) {
                        JSONObject exceptionOccurrence = exceptionOccurrences.optJSONObject(i);
                        String exceptionOriginalStart = convertOriginalStartDate(exceptionOccurrence.optString("originalStart"));
                        LOGGER.debug("Looking at occurrence " + exceptionOriginalStart + " for " + originalDateZulu);
                        if (originalDateZulu.equals(exceptionOriginalStart)) {
                            updateExceptionOccurrence(modifiedOccurrence, exceptionOccurrence.getString("id"));
                            occurrenceFound = true;
                            break;
                        }
                    }
                }
                if (!occurrenceFound) {
                    createNewModifiedOccurrence(modifiedOccurrence, existingJsonEvent.optString("id"), originalDateZulu);
                }
            }
        }

        /**
         * Create a new modified occurrence on event.
         * @param modifiedOccurrence modified occurrence vEvent
         * @param masterEventId master graph event id
         * @param originalDateZulu original date in zulu format
         * @throws IOException on error
         * @throws JSONException on error
         */
        private void createNewModifiedOccurrence(VObject modifiedOccurrence, String masterEventId, String originalDateZulu) throws IOException, JSONException {
            // assume instance is on same day in UTC timezone
            String startDateTime = originalDateZulu.substring(0, 10) + "T00:00:00.0000000";
            String endDateTime = originalDateZulu.substring(0, 10) + "T23:59:59.9999999";
            // search for occurrence in master event instances
            GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder().setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(masterEventId)
                    .setChildType("instances")
                    .setStartDateTime(startDateTime)
                    .setEndDateTime(endDateTime));

            JSONArray occurrences = graphResponse.optJSONArray("value");
            if (occurrences != null && occurrences.length() > 0) {
                for (int i = 0; i < occurrences.length(); i++) {
                    JSONObject occurrence = occurrences.getJSONObject(i);
                    String occurrenceId = occurrence.optString("id");
                    if (occurrenceId != null) {
                        updateExceptionOccurrence(modifiedOccurrence, occurrenceId);
                    }
                }
            } else {
                LOGGER.warn("No occurrence found for " + originalDateZulu);
            }
        }

        private JSONObject findOccurrence(String masterEventId, String originalDateZulu) throws IOException {
            String startDateTime = originalDateZulu.substring(0, 10) + "T00:00:00.0000000";
            String endDateTime = originalDateZulu.substring(0, 10) + "T23:59:59.9999999";

            GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(masterEventId)
                    .setChildType("instances")
                    .setStartDateTime(startDateTime)
                    .setEndDateTime(endDateTime));

            JSONArray occurrences = graphResponse.optJSONArray("value");
            if (occurrences != null && occurrences.length() > 0) {
                return occurrences.optJSONObject(0);
            }
            LOGGER.warn("No occurrence found for " + originalDateZulu);
            return null;
        }

        private void updateExceptionOccurrence(VObject modifiedOccurrence, String exceptionOccurrenceId) throws IOException, JSONException {
            LOGGER.debug("Updating occurrence " + modifiedOccurrence.getPropertyValue("SUMMARY") + " " + modifiedOccurrence.getPropertyValue("RECURRENCE-ID"));

            GraphObject graphEventOccurrence = buildJsonEvent(modifiedOccurrence);

            GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                    .setMethod(HttpPatch.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(exceptionOccurrenceId)
                    .setJsonBody(graphEventOccurrence));

            LOGGER.debug("Updated occurrence: " + graphResponse.jsonObject.toString());
        }

        private GraphObject buildJsonEvent(VObject vEvent) throws JSONException, IOException {
            GraphObject newGraphEvent = new GraphObject();

            newGraphEvent.put("subject", vEvent.getPropertyValue("SUMMARY"));

            // set start and end date
            VProperty dtStart = vEvent.getProperty("DTSTART");
            String dtStartTzid = dtStart.getParamValue("TZID");
            newGraphEvent.put("start", new JSONObject().put("dateTime", vCalendar.convertCalendarDateToGraph(dtStart.getValue(), dtStartTzid)).put("timeZone", dtStartTzid));

            VProperty dtEnd = vEvent.getProperty("DTEND");
            String dtEndTzid = dtEnd.getParamValue("TZID");
            newGraphEvent.put("end", new JSONObject().put("dateTime", vCalendar.convertCalendarDateToGraph(dtEnd.getValue(), dtEndTzid)).put("timeZone", dtEndTzid));

            VProperty descriptionProperty = vEvent.getProperty("DESCRIPTION");
            String description = null;
            if (descriptionProperty != null) {
                // prefer html description
                description = descriptionProperty.getParamValue("ALTREP");
            }
            if (description != null && description.startsWith("data:text/html,")) {
                description = URIUtil.decode(description.replaceFirst("data:text/html,", ""));
                newGraphEvent.put("body", new JSONObject().put("content", description).put("contentType", "html"));
            } else if (descriptionProperty != null) {
                description = descriptionProperty.getValue();
                newGraphEvent.put("body", new JSONObject().put("content", description).put("contentType", "text"));
            }

            String location = vEvent.getPropertyValue("LOCATION");
            newGraphEvent.put("location", new JSONObject().put("displayName", location));

            newGraphEvent.put("class", convertClassToExchange(vEvent.getPropertyValue("CLASS")));

            newGraphEvent.setCategories(vEvent.getPropertyValue("CATEGORIES"));
            // Collect categories on multiple lines
            List<VProperty> categories = vEvent.getProperties("CATEGORIES");
            if (categories != null) {
                HashSet<String> categoryValues = new HashSet<>();
                for (VProperty category : categories) {
                    categoryValues.add(category.getValue());
                }
                newGraphEvent.setCategories(StringUtil.join(categoryValues, ","));
            }

            if (vCalendar.isMeeting()) {
                // build attendee list
                JSONArray attendees = new JSONArray();
                newGraphEvent.put("attendees", attendees);

                List<VProperty> attendeeProperties = vEvent.getProperties("ATTENDEE");
                if (attendeeProperties != null) {
                    for (VProperty property : attendeeProperties) {
                        String attendeeEmail = vCalendar.getEmailValue(property);
                        if (attendeeEmail != null && attendeeEmail.indexOf('@') >= 0) {
                            String cn = property.getParamValue("CN");
                            JSONObject jsonAttendee = new JSONObject()
                                    .put("emailAddress", new JSONObject().put("name", cn)
                                            .put("address", attendeeEmail));

                            String attendeeRole = property.getParamValue("ROLE");
                            String cutype = property.getParamValue("CUTYPE");
                            if ("ROOM".equals(cutype) || "RESOURCE".equals(cutype)) {
                                jsonAttendee.put("type", "resource");
                            } else if ("OPT-PARTICIPANT".equals(attendeeRole) || "NON-PARTICIPANT".equals(attendeeRole)) {
                                jsonAttendee.put("type", "optional");
                            } else {
                                // default to required per RFC 5545 section 3.2.16
                                jsonAttendee.put("type", "required");
                            }
                            attendees.put(jsonAttendee);
                        }
                    }
                }
            }

            return newGraphEvent;
        }

        private void deleteEventOccurrence(String id, String exDateValue) throws IOException, JSONException {
            String startDateTime = exDateValue.substring(0, 10) + "T00:00:00.0000000";
            String endDateTime = exDateValue.substring(0, 10) + "T23:59:59.9999999";
            GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder().setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("events")
                    .setObjectId(id)
                    .setChildType("instances")
                    .setStartDateTime(startDateTime)
                    .setEndDateTime(endDateTime));

            JSONArray occurrences = graphResponse.optJSONArray("value");
            if (occurrences != null && occurrences.length() > 0) {
                for (int i = 0; i < occurrences.length(); i++) {
                    JSONObject occurrence = occurrences.getJSONObject(i);
                    String occurrenceId = occurrence.optString("id");
                    if (occurrenceId != null) {
                        executeJsonRequest(new GraphRequestBuilder().setMethod(HttpDelete.METHOD_NAME)
                                .setMailbox(folderId.mailbox)
                                .setObjectType("events")
                                .setObjectId(occurrenceId));
                    }
                }
            }
        }

        /**
         * Compute the To Do reminder from the first VALARM of a VTODO.
         * To Do reminders are absolute, a relative trigger is applied to DTSTART, or DUE with RELATED=END.
         *
         * @param vTodo VTODO object
         * @return reminder UTC date time in Graph format, or null when there is no usable alarm
         * @throws IOException on invalid date
         */
        private String getTaskReminderDateTime(VObject vTodo) throws IOException {
            VObject vAlarm = vTodo.getFirstVAlarm();
            VProperty trigger = vAlarm == null ? null : vAlarm.getProperty("TRIGGER");
            if (trigger == null || trigger.getValue() == null || trigger.getValue().isEmpty()) {
                return null;
            }
            String triggerValue = trigger.getValue();
            Date reminderDate;
            if ("DATE-TIME".equalsIgnoreCase(trigger.getParamValue("VALUE"))) {
                reminderDate = parseTaskDate(triggerValue, null);
            } else {
                Long offset = parseDuration(triggerValue);
                VProperty anchor = vTodo.getProperty("END".equalsIgnoreCase(trigger.getParamValue("RELATED")) ? "DUE" : "DTSTART");
                if (anchor == null) {
                    // clients often set a relative alarm on a task with only a due date
                    anchor = vTodo.getProperty("DUE");
                }
                if (offset == null || anchor == null || anchor.getValue() == null) {
                    LOGGER.debug("Ignore task alarm trigger " + triggerValue);
                    return null;
                }
                String anchorTzid = anchor.getParamValue("TZID");
                if (anchorTzid == null && !anchor.getValue().endsWith("Z")) {
                    anchorTzid = vCalendar.getVTimezone().getPropertyValue("TZID");
                }
                reminderDate = new Date(parseTaskDate(anchor.getValue(), anchorTzid).getTime() + offset);
            }
            SimpleDateFormat graphFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH);
            graphFormat.setTimeZone(GMT_TIMEZONE);
            return graphFormat.format(reminderDate);
        }

        /**
         * Parse an iCalendar date or date time, UTC when it ends with Z.
         *
         * @param value date (yyyyMMdd) or date time (yyyyMMdd'T'HHmmss[Z])
         * @param tzid  timezone id for a local value
         * @return date
         * @throws IOException on invalid date
         */
        private Date parseTaskDate(String value, String tzid) throws IOException {
            TimeZone timeZone;
            if (value.endsWith("Z") || tzid == null) {
                timeZone = GMT_TIMEZONE;
            } else {
                timeZone = vCalendar.getStandardTimezoneId(tzid);
            }
            String pattern = value.length() == 8 ? "yyyyMMdd" : "yyyyMMdd'T'HHmmss";
            SimpleDateFormat parser = new SimpleDateFormat(pattern, Locale.ENGLISH);
            parser.setTimeZone(timeZone);
            try {
                return parser.parse(value.endsWith("Z") ? value.substring(0, value.length() - 1) : value);
            } catch (ParseException e) {
                throw new IOException("Invalid date " + value + " with tzid " + tzid);
            }
        }

        private JSONObject buildJsonTask(VObject vTodo) throws JSONException, IOException {
            JSONObject jsonEvent = new JSONObject();
            GraphObject localGraphObject = new GraphObject(jsonEvent);

            localGraphObject.put("summary", vTodo.getPropertyValue("SUMMARY"));

            localGraphObject.setTaskImportanceFromVTodo(vTodo);
            localGraphObject.setTaskStatusFromVTodo(vTodo);

            // TODO refactor duplicate code with event
            VProperty descriptionProperty = vTodo.getProperty("DESCRIPTION");
            String description = null;
            if (descriptionProperty != null) {
                description = vTodo.getProperty("DESCRIPTION").getParamValue("ALTREP");
            }
            if (description != null && description.startsWith("data:text/html,")) {
                description = URIUtil.decode(description.replaceFirst("data:text/html,", ""));
                jsonEvent.put("body", new JSONObject().put("content", description).put("contentType", "html"));
            } else {
                description = vTodo.getPropertyValue("DESCRIPTION");
                jsonEvent.put("body", new JSONObject().put("content", description).put("contentType", "text"));
            }

            VProperty dtStart = vTodo.getProperty("DTSTART");
            if (dtStart != null) {
                String dtStartTzid = dtStart.getParamValue("TZID");
                if (dtStartTzid == null) {
                    dtStartTzid = vCalendar.getVTimezone().getPropertyValue("TZID");
                }
                jsonEvent.put("startDateTime", new JSONObject().put("dateTime", vCalendar.convertCalendarDateToGraph(dtStart.getValue(), dtStartTzid)).put("timeZone", dtStartTzid));
            }

            VProperty due = vTodo.getProperty("DUE");
            if (due != null) {
                String dueTzid = due.getParamValue("TZID");
                if (dueTzid == null) {
                    dueTzid = vCalendar.getVTimezone().getPropertyValue("TZID");
                }
                jsonEvent.put("dueDateTime", new JSONObject().put("dateTime", vCalendar.convertCalendarDateToGraph(due.getValue(), dueTzid)).put("timeZone", dueTzid));
            }

            // only set the reminder when the client sends an alarm: clients without task alarms (e.g. org-caldav)
            // would otherwise clear reminders set in To Do on every update
            String reminderDateTime = getTaskReminderDateTime(vTodo);
            if (reminderDateTime != null) {
                jsonEvent.put("isReminderOn", true);
                jsonEvent.put("reminderDateTime", new JSONObject().put("dateTime", reminderDateTime).put("timeZone", "UTC"));
            }

            VProperty completed = vTodo.getProperty("COMPLETED");
            if (completed != null) {
                String completedTzid = completed.getParamValue("TZID");
                if (completedTzid == null) {
                    completedTzid = vCalendar.getVTimezone().getPropertyValue("TZID");
                }
                jsonEvent.put("completedDateTime", new JSONObject().put("dateTime", vCalendar.convertCalendarDateToGraph(completed.getValue(), completedTzid)).put("timeZone", completedTzid));
            }

            localGraphObject.setCategories(vTodo.getPropertyValue("CATEGORIES"));
            // Collect categories on multiple lines
            List<VProperty> categories = vTodo.getProperties("CATEGORIES");
            if (categories != null) {
                HashSet<String> categoryValues = new HashSet<>();
                for (VProperty category : categories) {
                    categoryValues.add(category.getValue());
                }
                localGraphObject.setCategories(StringUtil.join(categoryValues, ","));
            }

            return jsonEvent;
        }

    }

    /**
     * Override isExpired check with a lightweight Graph request.
     * The session is expired if the http client is closed or the token check fails,
     * network level errors and server errors are rethrown to avoid reauthentication.
     *
     * @return true if the session expired
     * @throws IOException on network error
     */
    @Override
    public boolean isExpired() throws IOException {
        if (httpClient.isClosed()) {
            LOGGER.debug("Http client instance is closed");
            return true;
        }
        boolean isExpired = false;
        try {
            checkToken();
        } catch (UnknownHostException | NoRouteToHostException |
                 SocketTimeoutException | SSLException | HttpServerErrorException exc) {
            throw exc;
        } catch (IOException e) {
            isExpired = true;
        }

        return isExpired;
    }

    protected void checkToken() throws IOException {
        executeJsonRequest(new GraphRequestBuilder().setMethod(HttpGet.METHOD_NAME).setObjectType("mailFolders").setSelect("id"));
    }

    /**
     * Convert iCalendar STATUS and X-MICROSOFT-CDO-BUSYSTATUS to Graph showAs.
     * Graph showAs values: free, tentative, busy, oof, workingElsewhere, unknown (case sensitive).
     *
     * @param status     iCalendar STATUS value, may be null
     * @param busyStatus X-MICROSOFT-CDO-BUSYSTATUS value, may be null
     * @return Graph showAs value or null if no usable value is provided
     */
    protected static String convertShowAs(String status, String busyStatus) {
        if ("TENTATIVE".equals(status)) {
            return "tentative";
        }
        if (busyStatus == null) {
            return null;
        }
        switch (busyStatus.toUpperCase()) {
            case "BUSY":
                return "busy";
            case "FREE":
                return "free";
            case "TENTATIVE":
                return "tentative";
            case "OOF":
                return "oof";
            case "WORKINGELSEWHERE":
                return "workingElsewhere";
            default:
                return null;
        }
    }

    protected static String convertHtmlToText(String htmlText) {
        StringBuilder builder = new StringBuilder();

        HtmlCleaner cleaner = new HtmlCleaner();
        cleaner.getProperties().setDeserializeEntities(true);
        try {
            TagNode node = cleaner.clean(new StringReader(htmlText));
            convertNodeToText(node, builder);
        } catch (IOException e) {
            LOGGER.error("Error converting html to text", e);
        }
        return builder.toString();
    }

    private static void convertNodeToText(TagNode node, StringBuilder builder) {
        for (BaseToken child : node.getAllChildren()) {
            if (child instanceof TagNode) {
                TagNode childNode = (TagNode) child;
                if ("a".equals(childNode.getName())) {
                    String href = childNode.getAttributeByName("href");
                    String text = childNode.getText().toString().trim();
                    if (href != null && !href.equals(text)) {
                        builder.append(text).append(" (").append(href).append(")");
                        continue;
                    }
                }
                // recurse into child elements
                convertNodeToText(childNode, builder);
            } else if (child instanceof ContentNode) {
                builder.append(((ContentNode) child).getContent());
            }
        }
    }

    private VProperty convertBodyToVproperty(GraphObject graphObject) {
        String propertyName = "DESCRIPTION";
        JSONObject jsonBody = graphObject.optJSONObject("body");

        if (jsonBody == null) {
            return new VProperty(propertyName, "");
        } else {
            // body is html only over graph by default
            String content = jsonBody.optString("content");
            String contentType = jsonBody.optString("contentType");
            VProperty vProperty;

            if ("text".equals(contentType)) {
                vProperty = new VProperty(propertyName, content);
            } else {
                // html
                if (content != null) {
                    vProperty = new VProperty(propertyName, convertHtmlToText(content));
                    // remove CR LF from html content
                    content = content.replace("\n", "").replace("\r", "");
                    vProperty.addParam("ALTREP", "data:text/html," + URIUtil.encodeWithinQuery(content));
                } else {
                    vProperty = new VProperty(propertyName, null);
                }

            }
            return vProperty;
        }
    }

    private VProperty convertDateTimeTimeZoneToVproperty(String vPropertyName, JSONObject jsonDateTimeTimeZone, String originalStartTimeZone) throws DavMailException {

        if (jsonDateTimeTimeZone != null) {
            String timeZone = jsonDateTimeTimeZone.optString("timeZone");
            String dateTime = convertDateFromExchange(jsonDateTimeTimeZone.optString("dateTime"));

            if (originalStartTimeZone != null && !timeZone.equals(originalStartTimeZone)) {
                LOGGER.debug("originalStartTimeZone different from requested timeZone: " + originalStartTimeZone + " vs " + timeZone);
                // convert to original timezone to preserve time over DST

                try {
                    dateTime = DateUtil.convertDate(dateTime, "yyyyMMdd'T'HHmmss", timeZone, "yyyyMMdd'T'HHmmss", originalStartTimeZone);
                    timeZone = originalStartTimeZone;
                } catch (DavMailException e) {
                    LOGGER.warn("Unable to convert to original timezone: " + dateTime + ", " + originalStartTimeZone);
                }
            }

            VProperty vProperty = new VProperty(vPropertyName, dateTime);
            vProperty.addParam("TZID", timeZone);
            return vProperty;
        }
        return new VProperty(vPropertyName, null);
    }

    private VProperty convertEmailAddressToVproperty(String propertyName, JSONObject jsonEmailAddress) {
        VProperty attendeeProperty = new VProperty(propertyName, "mailto:" + jsonEmailAddress.optString("address"));
        attendeeProperty.addParam("CN", jsonEmailAddress.optString("name"));
        return attendeeProperty;
    }

    /**
     * Convert iCalendar CLASS value to Graph sensitivity value.
     * @param eventClass iCalendar CLASS (PUBLIC, PRIVATE, CONFIDENTIAL)
     * @return Graph sensitivity value (normal, private, confidential)
     */
    protected String convertClassToExchange(String eventClass) {
        if ("PRIVATE".equals(eventClass)) {
            return "private";
        } else if ("CONFIDENTIAL".equals(eventClass)) {
            return "confidential";
        } else {
            return "normal";
        }
    }

    private static final Pattern DURATION_PATTERN = Pattern.compile("([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?");

    /**
     * Parse an iCalendar duration (RFC 5545 section 3.3.6), e.g. -PT15M or -P1DT2H.
     *
     * @param duration iCalendar duration
     * @return duration in milliseconds, negative before the anchor, or null when invalid
     */
    protected static Long parseDuration(String duration) {
        Matcher matcher = DURATION_PATTERN.matcher(duration.trim());
        if (!matcher.matches() || duration.trim().endsWith("T") || duration.trim().endsWith("P")) {
            return null;
        }
        long seconds = 0;
        long[] unitSeconds = {7 * 24 * 3600, 24 * 3600, 3600, 60, 1};
        for (int i = 0; i < unitSeconds.length; i++) {
            String value = matcher.group(i + 2);
            if (value != null) {
                seconds += Long.parseLong(value) * unitSeconds[i];
            }
        }
        return "-".equals(matcher.group(1)) ? -seconds * 1000 : seconds * 1000;
    }

    private String convertDateTimeTimeZoneToTaskDate(Date exchangeDateValue) {
        String zuluDateValue = null;
        if (exchangeDateValue != null) {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd", Locale.ENGLISH);
            dateFormat.setTimeZone(GMT_TIMEZONE);
            zuluDateValue = dateFormat.format(exchangeDateValue);
        }
        return zuluDateValue;

    }

    protected class Contact extends ExchangeSession.Contact {
        // item id
        FolderId folderId;
        String id;

        protected Contact(GraphObject response) throws DavMailException {
            id = response.optString("id");
            etag = response.optString("@odata.etag");

            displayName = response.optString("displayname");
            // drop urlcompname (client provided item name) for contacts, prefer more reliable id
            // we already have the id map as a workaround when client immediately requests with urlcompname
            itemName = StringUtil.base64ToUrl(id) + ".EML";

            // distribution list members
            JSONArray members = response.optJSONArray("members");
            if (members != null) {
                // this is a distribution list
                itemName = "DistList."+itemName;

                put("cn", response.optString("displayName"));
                // map distribution list notes to personalNotes
                put("personalNotes", response.optString("notes"));

                for (int i = 0; i < members.length(); i++) {
                    JSONObject member = members.optJSONObject(i);
                    if (member != null) {
                        String email = member.optString("id");
                        if (email != null && !email.isEmpty()) {
                            addMember("mailto:"+email);
                        }
                    }
                }
                return;
            }

            put("uid", response.optString("uid"));

            for (GraphField attribute : CONTACT_ATTRIBUTES) {
                String alias = attribute.getAlias();
                if (!alias.startsWith("smtpemail")) {
                    String value = response.optString(attribute);
                    if (value != null && !value.isEmpty()) {
                        put(alias, value);
                    }
                }
            }

            JSONArray emailAddresses = response.optJSONArray("emailAddresses");
            if (emailAddresses != null) {
                for (int i = 0; i < emailAddresses.length(); i++) {
                    JSONObject emailAddress = emailAddresses.optJSONObject(i);
                    if (emailAddress != null) {
                        String email = emailAddress.optString("address");
                        String type = emailAddress.optString("type");
                        if (email != null && !email.isEmpty()) {
                            if ("other".equals(type)) {
                                put("smtpemail3", email);
                            } else if ("personal".equals(type)) {
                                put("smtpemail2", email);
                            } else if ("work".equals(type)) {
                                put("smtpemail1", email);
                            }
                        }
                    }
                }
                // iterate a second time to fill unknown email types
                for (int i = 0; i < emailAddresses.length(); i++) {
                    JSONObject emailAddress = emailAddresses.optJSONObject(i);
                    if (emailAddress != null) {
                        String email = emailAddress.optString("address");
                        String type = emailAddress.optString("type");
                        if (email != null && !email.isEmpty()) {
                            if ("unknown".equals(type)) {
                                if (get("smtpemail1") == null) {
                                    put("smtpemail1", email);
                                } else if (get("smtpemail2") == null) {
                                    put("smtpemail2", email);
                                } else if (get("smtpemail3") == null) {
                                    put("smtpemail3", email);
                                }
                            }
                        }
                    }
                }
            }

        }

        protected Contact(String folderPath, String itemName, Map<String, String> properties, String etag, String noneMatch) {
            super(folderPath, itemName, properties, etag, noneMatch);
        }

        /**
         * Empty constructor for GalFind
         */
        protected Contact() {
        }

        /**
         * Create or update contact.
         * <a href="https://learn.microsoft.com/en-us/graph/api/user-post-contacts">user-post-contacts</a>
         *
         * @return action result
         * @throws IOException on error
         */
        @Override
        public ItemResult createOrUpdate() throws IOException {

            if ("IPM.DistList".equals(get("outlookmessageclass"))) {
                return createOrUpdateDistList();
            }
            FolderId folderId = getFolderId(folderPath);
            String id = null;
            String currentEtag = null;
            JSONObject jsonContact = getContactIfExists(folderId, itemName);
            if (jsonContact != null) {
                id = jsonContact.optString("id", null);
                currentEtag = new GraphObject(jsonContact).optString("changeKey");
            }

            ItemResult itemResult = new ItemResult();
            if ("*".equals(noneMatch)) {
                // create requested but already exists
                if (id != null) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            } else if (etag != null) {
                // update requested
                if (id == null || !etag.equals(currentEtag)) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            }

            try {
                JSONObject jsonObject = new JSONObject();
                GraphObject graphObject = new GraphObject(jsonObject);
                for (Map.Entry<String, String> entry : entrySet()) {
                    if ("keywords".equals(entry.getKey())) {
                        graphObject.setCategories(entry.getValue());
                    } else if ("bday".equals(entry.getKey())) {
                        graphObject.put(entry.getKey(), convertZuluToIso(entry.getValue()));
                    } else if ("anniversary".equals(entry.getKey())) {
                        graphObject.put(entry.getKey(), convertZuluToDate(entry.getValue()));
                    } else if ("photo".equals(entry.getKey())) {
                        LOGGER.debug("Contact has a photo");
                    } else if (!entry.getKey().startsWith("email") && !entry.getKey().startsWith("smtpemail")
                            && !"usersmimecertificate".equals(entry.getKey()) // not supported over Graph
                            && !"msexchangecertificate".equals(entry.getKey()) // not supported over Graph
                            && !"fileas".equals(entry.getKey()) && !"outlookmessageclass".equals(entry.getKey())
                            && !"subject".equals(entry.getKey())
                    ) {
                        graphObject.put(entry.getKey(), entry.getValue());
                    }
                }

                // force urlcompname
                graphObject.put("urlcompname", convertItemNameToEML(itemName));

                // handle emails
                JSONArray emailAddresses = new JSONArray();
                String smtpemail1 = get("smtpemail1");
                if (smtpemail1 != null) {
                    JSONObject emailAddress = new JSONObject();
                    emailAddress.put("address", smtpemail1);
                    emailAddress.put("type", "work");
                    emailAddresses.put(emailAddress);
                }

                String smtpemail2 = get("smtpemail2");
                if (smtpemail2 != null) {
                    JSONObject emailAddress = new JSONObject();
                    emailAddress.put("address", smtpemail2);
                    emailAddress.put("type", "personal");
                    emailAddresses.put(emailAddress);
                }

                String smtpemail3 = get("smtpemail3");
                if (smtpemail3 != null) {
                    JSONObject emailAddress = new JSONObject();
                    emailAddress.put("address", smtpemail3);
                    emailAddress.put("type", "other");
                    emailAddresses.put(emailAddress);
                }
                graphObject.put("emailAddresses", emailAddresses);

                GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder();
                if (id == null) {
                    graphRequestBuilder.setMethod(HttpPost.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("contactFolders")
                            .setObjectId(folderId.id)
                            .setChildType("contacts")
                            .setJsonBody(jsonObject);
                } else {
                    graphRequestBuilder.setMethod(HttpPatch.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("contactFolders")
                            .setObjectId(folderId.id)
                            .setChildType("contacts")
                            .setChildId(id)
                            .setJsonBody(jsonObject);
                }

                GraphObject graphResponse = executeGraphRequest(graphRequestBuilder);

                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug(graphResponse.toString(4));
                }

                itemResult.status = graphResponse.statusCode;

                updatePhoto(folderId, graphResponse.optString("id"));

                // reload to get latest etag
                graphResponse = new GraphObject(getContactIfExists(folderId, itemName));

                itemResult.itemName = itemName;
                itemResult.etag = graphResponse.optString("etag");

            } catch (JSONException e) {
                throw new IOException(e);
            }
            if (itemResult.status == HttpStatus.SC_CREATED) {
                LOGGER.debug("Created contact " + getHref());
            } else {
                LOGGER.debug("Updated contact " + getHref());
            }

            return itemResult;
        }

        /**
         * Create or update a distribution list over Graph API.
         * <a href="https://learn.microsoft.com/en-us/graph/api/resources/distributionlist">distributionList</a>
         *
         * @return action result
         * @throws IOException on error
         */
        private ItemResult createOrUpdateDistList() throws IOException {
            // ensure folderId is set from folderPath
            folderId = getFolderId(folderPath);

            String distListId = null;
            String currentEtag = null;
            Set<String> existingMembers = new HashSet<>();

            // strip DistList. prefix for the lookup
            JSONObject jsonDistList = getDistListIfExists(folderId, itemName);
            if (jsonDistList != null) {
                distListId = jsonDistList.optString("id", null);
                currentEtag = jsonDistList.optString("changeKey", null);
                // collect existing member emails (id field = key used in addMembers)
                JSONArray existingMembersArray = jsonDistList.optJSONArray("members");
                if (existingMembersArray != null) {
                    for (int i = 0; i < existingMembersArray.length(); i++) {
                        JSONObject member = existingMembersArray.optJSONObject(i);
                        if (member != null) {
                            String memberKey = member.optString("id");
                            if (memberKey != null && !memberKey.isEmpty()) {
                                existingMembers.add(memberKey);
                            }
                        }
                    }
                }
            }

            ItemResult itemResult = new ItemResult();
            if ("*".equals(noneMatch)) {
                // create requested but already exists
                if (distListId != null) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            } else if (etag != null) {
                // update requested
                if (distListId == null || !etag.equals(currentEtag)) {
                    itemResult.status = HttpStatus.SC_PRECONDITION_FAILED;
                    return itemResult;
                }
            }

            try {
                displayName = get("displayname");
                GraphObject graphObject = new GraphObject();
                graphObject.put("displayname", displayName);
                graphObject.put("notes", get("personalNotes"));

                if (distListId == null) {
                    // create distribution list
                    GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                            .setMethod(HttpPost.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("distributionlists")
                            .setJsonBody(graphObject));
                    itemResult.status = graphResponse.statusCode;
                    if (itemResult.status != HttpStatus.SC_CREATED) {
                        return itemResult;
                    }
                    distListId = graphResponse.optString("id");
                    LOGGER.debug("Created distribution list " + getHref());
                } else {
                    // update displayName and notes
                    GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                            .setMethod(HttpPatch.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("distributionlists")
                            .setObjectId(distListId)
                            .setJsonBody(graphObject));
                    itemResult.status = graphResponse.statusCode;
                    if (itemResult.status != HttpStatus.SC_OK) {
                        return itemResult;
                    }
                    LOGGER.debug("Updated distribution list " + getHref());
                }

                // compute desired members from mailto: URIs
                Set<String> desiredMembers = getDesiredMembers();

                // remove members no longer in the list
                Set<String> membersToRemove = new HashSet<>(existingMembers);
                membersToRemove.removeAll(desiredMembers);
                if (!membersToRemove.isEmpty()) {
                    JSONArray removeMembersArray = new JSONArray();
                    for (String email : membersToRemove) {
                        JSONObject memberObj = new JSONObject();
                        memberObj.put("key", email);
                        memberObj.put("type", "mailbox");
                        removeMembersArray.put(memberObj);
                    }
                    JSONObject removeBody = new JSONObject();
                    removeBody.put("members", removeMembersArray);
                    executeJsonRequest(new GraphRequestBuilder()
                            .setMethod(HttpPost.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("distributionlists")
                            .setObjectId(distListId)
                            .setAction("deleteMembers")
                            .setJsonBody(removeBody));
                }

                // add new members
                Set<String> membersToAdd = new LinkedHashSet<>(desiredMembers);
                membersToAdd.removeAll(existingMembers);
                if (!membersToAdd.isEmpty()) {
                    JSONArray addMembersArray = new JSONArray();
                    for (String email : membersToAdd) {
                        JSONObject memberObj = new JSONObject();
                        memberObj.put("key", email);
                        memberObj.put("type", "mailbox");
                        addMembersArray.put(memberObj);
                    }
                    JSONObject addBody = new JSONObject();
                    addBody.put("members", addMembersArray);
                    executeJsonRequest(new GraphRequestBuilder()
                            .setMethod(HttpPost.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("distributionlists")
                            .setObjectId(distListId)
                            .setAction("addMembers")
                            .setJsonBody(addBody));
                }

                itemResult.itemName = "DistList."+ StringUtil.base64ToUrl(distListId)+".EML";
                // reload to get latest etag
                JSONObject reloaded = getDistListIfExists(folderId, itemResult.itemName);
                if (reloaded != null) {
                    itemResult.etag = reloaded.optString("changeKey", null);
                }

            } catch (JSONException e) {
                throw new IOException(e);
            }
            return itemResult;
        }

        public Set<String> getDesiredMembers() {
            Set<String> desiredMembers = new LinkedHashSet<>();
            if (distributionListMembers != null) {
                for (String member : distributionListMembers) {
                    String email = member;
                    if (email.startsWith("mailto:")) {
                        email = email.substring(7);
                    }
                    if (!email.isEmpty()) {
                        desiredMembers.add(email);
                    }
                }
            }
            return desiredMembers;
        }

        private void updatePhoto(FolderId folderId, String contactId) throws IOException {
            String photo = get("photo");
            if (photo != null) {
                // convert image to jpeg
                byte[] resizedImageBytes = IOUtil.resizeImage(IOUtil.decodeBase64(photo), 90);

                // Upload resized image to contact photo endpoint
                JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpPut.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("contactFolders")
                        .setObjectId(folderId.id)
                        .setChildType("contacts")
                        .setChildId(contactId)
                        .setChildSuffix("photo/$value")
                        .setContentType("image/jpeg")
                        .setMimeContent(resizedImageBytes));

                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug(jsonResponse);
                }
            } else {
                // Delete the contact photo
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("contactFolders")
                        .setObjectId(folderId.id)
                        .setChildType("contacts")
                        .setChildId(contactId)
                        .setChildSuffix("photo"));
            }
        }
    }

    /**
     * Converts a Zulu date-time string to ISO format by removing unnecessary
     * precision in the fractional seconds if present.
     *
     * @param value a date-time string in Zulu format to be converted; may be null.
     * @return the converted date-time string in ISO format, or the original
     *         value if it was null.
     */
    private String convertZuluToIso(String value) {
        if (value != null) {
            return value.replace(".000Z", "Z");
        } else {
            return null;
        }
    }

    /**
     * Converts a Zulu date-time string to a basic day format by extracting the
     * date portion of the string before the "T" character.
     *
     * @param value a date-time string in Zulu format to be converted; may be null.
     *              The string is expected to contain a "T" character separating
     *              the date and time portions.
     * @return the extracted date portion as a string if the input contains "T",
     *         or the original input string if the "T" is not present or the input is null.
     */
    private String convertZuluToDate(String value) {
        if (value != null && value.contains("T")) {
            return value.substring(0, value.indexOf("T"));
        } else {
            return value;
        }
    }

    // special folders https://learn.microsoft.com/en-us/graph/api/resources/mailfolder
    @SuppressWarnings("SpellCheckingInspection")
    public enum WellKnownFolderName {
        archive,
        deleteditems,
        calendar, contacts, tasks,
        drafts, inbox, outbox, sentitems, junkemail,
        msgfolderroot,
        searchfolders
    }

    // https://www.rfc-editor.org/rfc/rfc6154.html map well-known names to special flags
    protected static HashMap<String, String> wellKnownFolderMap = new HashMap<>();

    static {
        wellKnownFolderMap.put(WellKnownFolderName.inbox.name(), ExchangeSession.INBOX);
        wellKnownFolderMap.put(WellKnownFolderName.archive.name(), ExchangeSession.ARCHIVE);
        wellKnownFolderMap.put(WellKnownFolderName.drafts.name(), ExchangeSession.DRAFTS);
        wellKnownFolderMap.put(WellKnownFolderName.junkemail.name(), ExchangeSession.JUNK);
        wellKnownFolderMap.put(WellKnownFolderName.sentitems.name(), ExchangeSession.SENT);
        wellKnownFolderMap.put(WellKnownFolderName.deleteditems.name(), ExchangeSession.TRASH);
        wellKnownFolderMap.put(WellKnownFolderName.outbox.name(), ExchangeSession.UNSENT);
    }

    protected static final HashSet<GraphField> IMAP_MESSAGE_ATTRIBUTES = new HashSet<>();
    protected static final HashSet<GraphField> IMAPUID_MESSAGE_ATTRIBUTES = new HashSet<>();

    static {
        // TODO: review, permanenturl is no longer relevant
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("permanenturl"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("changeKey"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("isDraft"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("isRead"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("receivedDateTime"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("lastModifiedDateTime"));

        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("urlcompname"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("uid"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("messageSize"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("imapUid"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("junk"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("flagStatus"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("messageFlags"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("lastVerbExecuted"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("read"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("deleted"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("date"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("lastmodified"));
        // OSX IMAP requests content-class
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("contentclass"));
        IMAP_MESSAGE_ATTRIBUTES.add(GraphField.get("keywords"));

        IMAPUID_MESSAGE_ATTRIBUTES.add(GraphField.get("uid"));
        IMAPUID_MESSAGE_ATTRIBUTES.add(GraphField.get("imapUid"));
    }

    protected static final HashSet<GraphField> IMAP_MESSAGE_DELTA_ATTRIBUTES = new HashSet<>();

    static {
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("changeKey"));
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("isDraft"));
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("isRead"));
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("receivedDateTime"));
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("lastModifiedDateTime"));
        IMAP_MESSAGE_DELTA_ATTRIBUTES.add(GraphField.get("keywords"));
    }

    protected static final HashSet<GraphField> CONTACT_ATTRIBUTES = new HashSet<>();

    static {
        CONTACT_ATTRIBUTES.add(GraphField.get("uid"));

        CONTACT_ATTRIBUTES.add(GraphField.get("imapUid"));
        // CONTACT_ATTRIBUTES.add(GraphField.get("etag")); replace with @odata.etag
        CONTACT_ATTRIBUTES.add(GraphField.get("urlcompname"));
        CONTACT_ATTRIBUTES.add(GraphField.get("keywords"));

        CONTACT_ATTRIBUTES.add(GraphField.get("extensionattribute1"));
        CONTACT_ATTRIBUTES.add(GraphField.get("extensionattribute2"));
        CONTACT_ATTRIBUTES.add(GraphField.get("extensionattribute3"));
        CONTACT_ATTRIBUTES.add(GraphField.get("extensionattribute4"));
        CONTACT_ATTRIBUTES.add(GraphField.get("bday"));
        CONTACT_ATTRIBUTES.add(GraphField.get("anniversary"));
        CONTACT_ATTRIBUTES.add(GraphField.get("businesshomepage"));
        CONTACT_ATTRIBUTES.add(GraphField.get("personalHomePage"));
        CONTACT_ATTRIBUTES.add(GraphField.get("cn"));
        CONTACT_ATTRIBUTES.add(GraphField.get("co"));
        CONTACT_ATTRIBUTES.add(GraphField.get("department"));
        CONTACT_ATTRIBUTES.add(GraphField.get("smtpemail1"));
        CONTACT_ATTRIBUTES.add(GraphField.get("smtpemail2"));
        CONTACT_ATTRIBUTES.add(GraphField.get("smtpemail3"));
        CONTACT_ATTRIBUTES.add(GraphField.get("facsimiletelephonenumber"));
        CONTACT_ATTRIBUTES.add(GraphField.get("givenName"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homeCity"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homeCountry"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homePhone"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homePostalCode"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homeState"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homeStreet"));
        CONTACT_ATTRIBUTES.add(GraphField.get("homepostofficebox"));
        CONTACT_ATTRIBUTES.add(GraphField.get("l"));
        CONTACT_ATTRIBUTES.add(GraphField.get("manager"));
        CONTACT_ATTRIBUTES.add(GraphField.get("mobile"));
        CONTACT_ATTRIBUTES.add(GraphField.get("namesuffix"));
        CONTACT_ATTRIBUTES.add(GraphField.get("nickname"));
        CONTACT_ATTRIBUTES.add(GraphField.get("o"));
        CONTACT_ATTRIBUTES.add(GraphField.get("pager"));
        CONTACT_ATTRIBUTES.add(GraphField.get("personaltitle"));
        CONTACT_ATTRIBUTES.add(GraphField.get("postalcode"));
        CONTACT_ATTRIBUTES.add(GraphField.get("postofficebox"));
        CONTACT_ATTRIBUTES.add(GraphField.get("profession"));
        CONTACT_ATTRIBUTES.add(GraphField.get("roomnumber"));
        CONTACT_ATTRIBUTES.add(GraphField.get("secretarycn"));
        CONTACT_ATTRIBUTES.add(GraphField.get("sn"));
        CONTACT_ATTRIBUTES.add(GraphField.get("spousecn"));
        CONTACT_ATTRIBUTES.add(GraphField.get("st"));
        CONTACT_ATTRIBUTES.add(GraphField.get("street"));
        CONTACT_ATTRIBUTES.add(GraphField.get("telephoneNumber"));
        CONTACT_ATTRIBUTES.add(GraphField.get("title"));
        CONTACT_ATTRIBUTES.add(GraphField.get("personalNotes"));
        CONTACT_ATTRIBUTES.add(GraphField.get("im"));
        CONTACT_ATTRIBUTES.add(GraphField.get("middlename"));
        CONTACT_ATTRIBUTES.add(GraphField.get("lastmodified"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherstreet"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherstate"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherpostofficebox"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherpostalcode"));
        CONTACT_ATTRIBUTES.add(GraphField.get("othercountry"));
        CONTACT_ATTRIBUTES.add(GraphField.get("othercity"));
        CONTACT_ATTRIBUTES.add(GraphField.get("haspicture"));
        CONTACT_ATTRIBUTES.add(GraphField.get("othermobile"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherTelephone"));
        CONTACT_ATTRIBUTES.add(GraphField.get("gender"));
        CONTACT_ATTRIBUTES.add(GraphField.get("private"));
        CONTACT_ATTRIBUTES.add(GraphField.get("sensitivity"));
        CONTACT_ATTRIBUTES.add(GraphField.get("fburl"));
        // certificates not supported over graph
        // CONTACT_ATTRIBUTES.add(GraphField.get("msexchangecertificate"));
        // CONTACT_ATTRIBUTES.add(GraphField.get("usersmimecertificate"));

        CONTACT_ATTRIBUTES.add(GraphField.get("homefax"));
        CONTACT_ATTRIBUTES.add(GraphField.get("internationalisdnnumber"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherHomePhone"));
        CONTACT_ATTRIBUTES.add(GraphField.get("otherBusinessTelephoneNumber"));
    }

    /**
     * EVENT_ATTRIBUTES to retrieve all fields including modified occurrences, EVENT_LIST_ATTRIBUTES for search
     */
    protected static final HashSet<GraphField> EVENT_LIST_ATTRIBUTES = new HashSet<>();
    protected static final HashSet<GraphField> EVENT_ATTRIBUTES = new HashSet<>();

    static {
        EVENT_LIST_ATTRIBUTES.add(GraphField.get("id"));
        EVENT_LIST_ATTRIBUTES.add(GraphField.get("urlcompname"));
        EVENT_LIST_ATTRIBUTES.add(GraphField.get("changeKey"));

        EVENT_ATTRIBUTES.add(GraphField.get("urlcompname"));
        EVENT_ATTRIBUTES.add(GraphField.get("allowNewTimeProposals"));
        EVENT_ATTRIBUTES.add(GraphField.get("attendees"));
        EVENT_ATTRIBUTES.add(GraphField.get("bodyPreview"));
        EVENT_ATTRIBUTES.add(GraphField.get("body"));
        EVENT_ATTRIBUTES.add(GraphField.get("cancelledOccurrences"));
        EVENT_ATTRIBUTES.add(GraphField.get("categories"));
        EVENT_ATTRIBUTES.add(GraphField.get("changeKey"));
        EVENT_ATTRIBUTES.add(GraphField.get("createdDateTime"));
        EVENT_ATTRIBUTES.add(GraphField.get("dtstamp"));
        EVENT_ATTRIBUTES.add(GraphField.get("end"));
        EVENT_ATTRIBUTES.add(GraphField.get("exceptionOccurrences"));
        EVENT_ATTRIBUTES.add(GraphField.get("hasAttachments"));
        EVENT_ATTRIBUTES.add(GraphField.get("iCalUId"));
        EVENT_ATTRIBUTES.add(GraphField.get("transactionId"));
        EVENT_ATTRIBUTES.add(GraphField.get("calendaruid"));
        EVENT_ATTRIBUTES.add(GraphField.get("id"));
        EVENT_ATTRIBUTES.add(GraphField.get("importance"));
        EVENT_ATTRIBUTES.add(GraphField.get("isAllDay"));
        EVENT_ATTRIBUTES.add(GraphField.get("isCancelled"));
        EVENT_ATTRIBUTES.add(GraphField.get("isOnlineMeeting"));
        EVENT_ATTRIBUTES.add(GraphField.get("onlineMeeting"));
        EVENT_ATTRIBUTES.add(GraphField.get("isOrganizer"));
        EVENT_ATTRIBUTES.add(GraphField.get("isReminderOn"));
        EVENT_ATTRIBUTES.add(GraphField.get("lastModifiedDateTime"));
        EVENT_ATTRIBUTES.add(GraphField.get("location"));
        EVENT_ATTRIBUTES.add(GraphField.get("locations"));
        EVENT_ATTRIBUTES.add(GraphField.get("organizer"));
        EVENT_ATTRIBUTES.add(GraphField.get("originalStartTimeZone"));
        EVENT_ATTRIBUTES.add(GraphField.get("originalStart"));
        EVENT_ATTRIBUTES.add(GraphField.get("recurrence"));
        EVENT_ATTRIBUTES.add(GraphField.get("reminderMinutesBeforeStart"));
        EVENT_ATTRIBUTES.add(GraphField.get("responseRequested"));
        EVENT_ATTRIBUTES.add(GraphField.get("responseStatus"));
        EVENT_ATTRIBUTES.add(GraphField.get("class"));
        EVENT_ATTRIBUTES.add(GraphField.get("showAs"));
        EVENT_ATTRIBUTES.add(GraphField.get("start"));
        EVENT_ATTRIBUTES.add(GraphField.get("subject"));
        EVENT_ATTRIBUTES.add(GraphField.get("type"));

        EVENT_ATTRIBUTES.add(GraphField.get("xmozlastack"));
        EVENT_ATTRIBUTES.add(GraphField.get("xmozsnoozetime"));
    }

    protected class FolderId {
        protected static final String IPF_NOTE = "IPF.Note";
        protected static final String IPF_CONTACT = "IPF.Contact";
        protected static final String IPF_APPOINTMENT = "IPF.Appointment";
        protected static final String IPF_TASK = "IPF.Task";


        protected String mailbox;
        protected String id;
        protected String parentFolderId;
        protected String folderClass;

        public FolderId() {
        }

        public FolderId(String mailbox, String id) {
            this.mailbox = mailbox;
            this.id = id;
        }

        public FolderId(String mailbox, String id, String folderClass) {
            this.mailbox = mailbox;
            this.id = id;
            this.folderClass = folderClass;
        }

        public FolderId(String mailbox, WellKnownFolderName wellKnownFolderName) {
            this.mailbox = mailbox;
            this.id = wellKnownFolderName.name();
        }

        public FolderId(String mailbox, WellKnownFolderName wellKnownFolderName, String folderClass) {
            this.mailbox = mailbox;
            this.id = wellKnownFolderName.name();
            this.folderClass = folderClass;
        }

        public String getMailboxName() {
            if (mailbox == null) {
                return email;
            } else {
                return mailbox;
            }
        }

        public boolean isMail() {
            return IPF_NOTE.equals(folderClass);
        }

        public boolean isCalendar() {
            return IPF_APPOINTMENT.equals(folderClass);
        }

        public boolean isContact() {
            return IPF_CONTACT.equals(folderClass);
        }

        public boolean isTask() {
            return IPF_TASK.equals(folderClass);
        }

        public boolean isShared() {
            return mailbox != null && !mailbox.equalsIgnoreCase(email);
        }
    }

    HttpClientAdapter httpClient;
    O365Token token;

    /**
     * Default folder properties list
     */
    protected static final HashSet<GraphField> FOLDER_PROPERTIES = new HashSet<>();

    static {
        // reference at https://learn.microsoft.com/en-us/graph/api/resources/mailfolder
        FOLDER_PROPERTIES.add(GraphField.get("folderlastmodified"));
        FOLDER_PROPERTIES.add(GraphField.get("folderclass"));
        FOLDER_PROPERTIES.add(GraphField.get("ctag"));
        FOLDER_PROPERTIES.add(GraphField.get("uidNext"));
    }

    public GraphExchangeSession(HttpClientAdapter httpClient, O365Token token, String userName) throws IOException {
        this.httpClient = httpClient;
        this.token = token;
        this.userName = userName;

        buildSessionInfo(httpClient.getUri());

        // validate token is valid for graph
        try {
            checkToken();
        } catch (HttpTokenExpiredException e) {
            LOGGER.warn("Clear invalid token");
            // erase invalid token
            Settings.storeRefreshToken(userName, "");
            throw e;
        }
    }

    @Override
    public void close() {
        httpClient.close();
    }

    /**
     * Format date to exchange search format.
     * TODO: review
     *
     * @param date date object
     * @return formatted search date
     */
    @Override
    public String formatSearchDate(Date date) {
        SimpleDateFormat dateFormatter = new SimpleDateFormat(YYYY_MM_DD_T_HHMMSS_Z, Locale.ENGLISH);
        dateFormatter.setTimeZone(GMT_TIMEZONE);
        return dateFormatter.format(date);
    }

    @Override
    protected void buildSessionInfo(URI uri) throws IOException {
        currentMailboxPath = "/users/" + userName.toLowerCase();

        // assume email is username
        email = userName;
        int atIndex = email.indexOf("@");
        alias = atIndex >= 0 ? userName.substring(0, atIndex) : userName;

        LOGGER.debug("Current user email is " + email + ", alias is " + alias);
    }

    @Override
    public ExchangeSession.Message createMessage(String folderPath, String messageName, HashMap<String, String> properties, MimeMessage mimeMessage) throws IOException {
        byte[] mimeContent = IOUtil.encodeBase64(mimeMessage);

        // do we want created message to have draft flag?
        // draft is set for mapi PR_MESSAGE_FLAGS property combined with read flag by IMAPConnection, 8 means draft and 1 means read
        boolean isDraft = properties != null && ("8".equals(properties.get("draft")) || "9".equals(properties.get("draft")));

        // https://learn.microsoft.com/en-us/graph/api/user-post-messages

        FolderId folderId = getFolderId(folderPath);

        // create message in default drafts folder first
        GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                .setMethod(HttpPost.METHOD_NAME)
                .setContentType("text/plain")
                .setMimeContent(mimeContent)
                .setChildType("messages"));
        if (isDraft) {
            try {
                // we have the message in the right folder, apply flags
                applyMessageProperties(graphResponse, properties);
                graphResponse = executeGraphRequest(new GraphRequestBuilder()
                        .setMethod(HttpPatch.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(graphResponse.optString("id"))
                        .setJsonBody(graphResponse.jsonObject));

                graphResponse = executeGraphRequest(new GraphRequestBuilder().setMethod(HttpPost.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(graphResponse.optString("id"))
                        .setChildType("move")
                        .setJsonBody(new JSONObject().put("destinationId", folderId.id)));
            } catch (JSONException e) {
                throw new IOException(e);
            }
        } else {
            String draftMessageId = null;
            try {
                // save draft message id
                draftMessageId = graphResponse.getString("id");

                // try to recreate as non-draft in the target folder
                try {
                    // unset draft flag on returned draft message properties
                    graphResponse.put("messageFlags", "4");
                    // read flag travels in the draft property (1 = read, see ImapConnection)
                    graphResponse.put("read", properties != null && "1".equals(properties.get("draft")));
                    applyMessageProperties(graphResponse, properties);
                    // the recreated message would otherwise carry the upload time and no
                    // Received: headers: Graph ignores receivedDateTime, sentDateTime and
                    // internetMessageHeaders on creation, but honours the MAPI properties
                    preserveMimeOrigin(graphResponse, mimeMessage, properties);

                    // now use this to recreate message in the right folder
                    graphResponse = executeGraphRequest(new GraphRequestBuilder()
                            .setMethod(HttpPost.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("mailFolders")
                            .setObjectId(folderId.id)
                            .setJsonBody(graphResponse.jsonObject)
                            .setChildType("messages"));
                } catch (HttpBadRequestException | HttpMethodNotAllowedException e) {
                    // re-creation to clear draft flag failed (e.g. embedded messages, complex content types)
                    // try Fast Transfer Stream export/import workaround, additional MailboxItem.ImportExport and User.Read.All scoper required
                    try {
                        LOGGER.warn("JSON message re-creation failed, trying Fast Transfer Stream import workaround");
                        graphResponse = importMessageViaFastTransferStream(draftMessageId, folderId);
                    } catch (HttpForbiddenException ftsException) {
                        // Fast Transfer Stream import also failed, fall back to moving the draft as-is
                        LOGGER.warn("Fast Transfer Stream import workaround failed, need the MailboxItem.ImportExport and User.Read.All scopes, moving draft instead");
                        applyMessageProperties(graphResponse, properties);
                        graphResponse = executeGraphRequest(new GraphRequestBuilder()
                                .setMethod(HttpPost.METHOD_NAME)
                                .setMailbox(folderId.mailbox)
                                .setObjectType("messages")
                                .setObjectId(draftMessageId)
                                .setChildType("move")
                                .setJsonBody(new JSONObject().put("destinationId", folderId.id)));
                        // draft was moved, don't delete it
                        draftMessageId = null;
                    }
                }

            } catch (JSONException e) {
                throw new IOException(e);
            } finally {
                // delete draft message (only if re-creation succeeded)
                if (draftMessageId != null) {
                    executeJsonRequest(new GraphRequestBuilder()
                            .setMethod(HttpDelete.METHOD_NAME)
                            .setObjectType("messages")
                            .setObjectId(draftMessageId));
                }
            }

        }

        return getMessage(folderId, graphResponse.optString("id"));
    }

    /**
     * Copy delivery time, submit time and transport headers of an appended MIME message
     * to the MAPI properties Graph accepts on creation, so the recreated message keeps
     * its original Date, INTERNALDATE, Received: and threading headers.
     *
     * @param graphResponse message properties about to be posted
     * @param mimeMessage   appended MIME message
     * @param properties    IMAP APPEND properties (datereceived is the INTERNALDATE)
     * @throws JSONException on JSON error
     */
    private void preserveMimeOrigin(GraphObject graphResponse, MimeMessage mimeMessage, Map<String, String> properties) throws JSONException {
        SimpleDateFormat dateFormatter = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ENGLISH);
        dateFormatter.setTimeZone(GMT_TIMEZONE);
        Date sentDate = null;
        try {
            sentDate = mimeMessage.getSentDate();
        } catch (MessagingException e) {
            LOGGER.warn("Unable to read sent date of appended message: " + e.getMessage());
        }

        String deliveryTime = properties == null ? null : properties.get("datereceived");
        if (deliveryTime == null && sentDate != null) {
            deliveryTime = dateFormatter.format(sentDate);
        }
        if (deliveryTime != null) {
            graphResponse.put("deliverytime", deliveryTime);
        }
        if (sentDate != null) {
            graphResponse.put("clientsubmittime", dateFormatter.format(sentDate));
        }
        StringBuilder headers = new StringBuilder();
        Enumeration<String> headerLines = null;
        try {
            headerLines = mimeMessage.getAllHeaderLines();
        } catch (MessagingException e) {
            LOGGER.warn("Unable to read header lines of appended message: " + e.getMessage());
        }
        if (headerLines != null) {
            while (headerLines.hasMoreElements()) {
                headers.append(headerLines.nextElement()).append("\r\n");
            }
        }
        if (headers.length() > 0) {
            graphResponse.put("messageheaders", headers.toString());
        }
        // threading headers are not among those Exchange rebuilds from the
        // transport headers, but have MAPI properties of their own
        String inReplyTo = getMessageHeader(mimeMessage, "In-Reply-To");
        if (inReplyTo != null) {
            graphResponse.put("inreplyto", inReplyTo.trim());
        }
        String references = getMessageHeader(mimeMessage, "References");
        if (references != null) {
            graphResponse.put("references", references.trim());
        }
    }

    /**
     * Import a draft message into a target folder as a non-draft using the Fast Transfer Stream export/import workaround.
     * Requires MailboxItem.ImportExport and User.Read.All scopes.
     *
     * @param draftMessageId the id of the draft message to import
     * @param folderId the target folder id
     * @return the imported message as a GraphObject
     * @throws IOException on error
     * @see <a href="https://learn.microsoft.com/en-us/graph/mailbox-import-export-concept-overview">Mailbox import/export overview</a>
     * @see <a href="https://glenscales.substack.com/p/work-around-for-importing-mime-messages">Work around for importing MIME messages</a>
     */
    private GraphObject importMessageViaFastTransferStream(String draftMessageId, FolderId folderId) throws IOException {
        try {
            // Get primary mailbox id from exchange settings (requires User.Read.All)
            JSONObject exchangeSettings = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("settings/exchange"));
            String primaryMailboxId = exchangeSettings.getString("primaryMailboxId");

            // Export message via Fast Transfer Stream
            JSONObject exportResult = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpPost.METHOD_NAME)
                    .setObjectType("mailboxes").setObjectId(primaryMailboxId).setChildType("exportItems")
                    .setJsonBody(new JSONObject().put("itemIds", new JSONArray().put(draftMessageId))));
            String base64Fts = exportResult.getJSONArray("value").getJSONObject(0).getString("data");
            byte[] ftsData = IOUtil.decodeBase64(base64Fts);

            // Patch PidTagMessageFlags in the FTS stream
            // PidTagMessageFlags property tag: PT_LONG (0x0003) + PropId 0x0E07 => bytes 03 00 07 0E
            patchMessageFlags(ftsData);

            // Create import session
            JSONObject importSession = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpPost.METHOD_NAME)
                    .setObjectType("mailboxes").setObjectId(primaryMailboxId).setChildType("createImportSession"));
            String importUrl = importSession.getString("importUrl");

            // Upload modified FTS to target folder
            JSONObject uploadRequest = new JSONObject()
                    .put("FolderId", folderId.id)
                    .put("Mode", "create")
                    .put("Data", IOUtil.encodeBase64AsString(ftsData));
            JSONObject uploadResult = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpPost.METHOD_NAME)
                    .setUrl(importUrl)
                    .setSkipAuthorization()
                    .setJsonBody(uploadRequest));

            // map itemId from import response to id for the calling code
            return new GraphObject().put("id", uploadResult.getString("itemId"));
        } catch (JSONException e) {
            throw new IOException("FTS import failed: " + e.getMessage(), e);
        }
    }

    /**
     * Find and patch PidTagMessageFlags (0x0E07) in an FTS byte stream.
     * Clears the MSGFLAG_UNSENT (0x0008) bit and sets MSGFLAG_SUBMIT (0x0004) bit
     * to make the message appear as a sent/non-draft message.
     *
     * @param data the FTS byte array to patch in-place
     */
    static void patchMessageFlags(byte[] data) {
        // PidTagMessageFlags property tag in little-endian: PT_LONG=0x0003, PropId=0x0E07 => bytes: 03 00 07 0E
        byte[] pattern = {0x03, 0x00, 0x07, 0x0E};
        int tagIndex = findPattern(data, pattern);
        if (tagIndex >= 0) {
            int valueOffset = tagIndex + 4; // PT_LONG value follows the 4-byte tag
            if (valueOffset + 4 <= data.length) {
                int oldFlags = (data[valueOffset] & 0xFF)
                        | ((data[valueOffset + 1] & 0xFF) << 8)
                        | ((data[valueOffset + 2] & 0xFF) << 16)
                        | ((data[valueOffset + 3] & 0xFF) << 24);
                int newFlags = (oldFlags & ~0x0008) | 0x0004; // clear UNSENT, set SUBMIT
                data[valueOffset] = (byte) (newFlags & 0xFF);
                data[valueOffset + 1] = (byte) ((newFlags >> 8) & 0xFF);
                data[valueOffset + 2] = (byte) ((newFlags >> 16) & 0xFF);
                data[valueOffset + 3] = (byte) ((newFlags >> 24) & 0xFF);
                LOGGER.debug("Patched PidTagMessageFlags: 0x" + Integer.toHexString(oldFlags) +
                        " -> 0x" + Integer.toHexString(newFlags));
            }
        } else {
            LOGGER.warn("PidTagMessageFlags not found in FTS stream");
        }
    }

    /**
     * Find pattern in byte array
     * @param data byte array
     * @param pattern pattern to find
     * @return pattern offset or -1 if not found
     */
    private static int findPattern(byte[] data, byte[] pattern) {
        for (int i = 0; i <= data.length - pattern.length; i++) {
            boolean match = true;
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Get message header value from MIME message.
     * Warn on error, do not throw exception.
     * @param mimeMessage MIME message
     * @param headerName header name
     * @return header value
     */
    protected String getMessageHeader(MimeMessage mimeMessage, String headerName) {
        String headerValue = null;
        try {
            headerValue = mimeMessage.getHeader(headerName, " ");
        } catch (MessagingException e) {
            LOGGER.warn("Unable to read header '" + headerName + "' of appended message: " + e.getMessage());
        }
        return headerValue;
    }

    protected Message getMessage(FolderId folderId, String messageId) throws IOException {
        return buildMessage(folderId, executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("messages")
                .setMailbox(folderId.mailbox)
                .setObjectId(messageId)
                .setSelectFields(IMAP_MESSAGE_ATTRIBUTES)));
    }

    protected Message getImapUidMessage(FolderId folderId, String messageId) throws IOException {
        // save one request if copyuid is disabled
        if (!Settings.getBooleanProperty("davmail.imapEnableCopyUid", true)) {
            return null;
        }

        return buildMessage(folderId, executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("messages")
                .setMailbox(folderId.mailbox)
                .setObjectId(messageId)
                .setSelectFields(IMAPUID_MESSAGE_ATTRIBUTES)));
    }

    private void applyMessageProperties(GraphObject graphResponse, Map<String, String> properties) throws JSONException {
        if (properties != null) {
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                if ("read".equals(entry.getKey())) {
                    graphResponse.put(entry.getKey(), "1".equals(entry.getValue()));
                } else if ("junk".equals(entry.getKey())) {
                    graphResponse.put(entry.getKey(), entry.getValue());
                } else if ("flagged".equals(entry.getKey())) {
                    graphResponse.put("flagStatus", entry.getValue());
                } else if ("answered".equals(entry.getKey())) {
                    graphResponse.put("lastVerbExecuted", entry.getValue());
                    if (REPLYTOSENDER.equals(entry.getValue())) {
                        graphResponse.put("iconIndex", REPLIED_ICON);
                    }
                } else if ("forwarded".equals(entry.getKey())) {
                    graphResponse.put("lastVerbExecuted", entry.getValue());
                    if (FORWARD.equals(entry.getValue())) {
                        graphResponse.put("iconIndex", FORWARDED_ICON);
                    }
                } else if ("deleted".equals(entry.getKey())) {
                    graphResponse.put(entry.getKey(), entry.getValue());
                } else if ("datereceived".equals(entry.getKey())) {
                    graphResponse.put(entry.getKey(), entry.getValue());
                } else if ("keywords".equals(entry.getKey())) {
                    graphResponse.setCategories(entry.getValue());
                }
            }
        }
    }

    protected class Message extends ExchangeSession.Message {
        protected FolderId folderId;
        protected String id;

        @Override
        public String getPermanentId() {
            return id;
        }

        @Override
        protected InputStream getMimeHeaders() {
            InputStream result = null;
            try {
                HashSet<GraphField> selectFields = new HashSet<>();
                selectFields.add(GraphField.get("from"));
                selectFields.add(GraphField.get("messageheaders"));

                GraphObject graphResponse = new GraphObject(executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpGet.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(id)
                        .setSelectFields(selectFields)));

                String messageHeaders = graphResponse.optString("messageheaders");

                // alternative: use parsed headers response.optJSONArray("internetMessageHeaders");
                if (messageHeaders != null
                        // workaround for broken message headers on Exchange 2010
                        && messageHeaders.toLowerCase().contains("message-id:")) {
                    String from = graphResponse.optString("from");
                    // workaround for messages in Sent folder
                    if (from != null && !messageHeaders.contains("From:")) {
                        messageHeaders = "From: " + MimeUtility.encodeText(from, "UTF-8", null) + '\r' + '\n' + messageHeaders;
                    }

                    result = new ByteArrayInputStream(messageHeaders.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                LOGGER.warn("Unable to get message headers: " + e.getMessage(), e);
            }

            return result;

        }
    }

    private Message buildMessage(FolderId folderId, JSONObject response) {
        Message message = new Message();
        GraphObject graphResponse = new GraphObject(response);

        try {
            // get item id
            message.id = graphResponse.getString("id");

            message.read = graphResponse.getBoolean("isRead");
            message.draft = graphResponse.getBoolean("isDraft");
            message.date = graphResponse.getString("receivedDateTime");

            String lastmodified = graphResponse.optString("lastModifiedDateTime");
            message.recent = !message.read && lastmodified != null && lastmodified.equals(message.date);

            message.keywords = graphResponse.optString("keywords");

        } catch (JSONException e) {
            LOGGER.warn("Error parsing message " + e.getMessage(), e);
        }

        JSONArray singleValueExtendedProperties = response.optJSONArray("singleValueExtendedProperties");
        if (singleValueExtendedProperties != null) {
            for (int i = 0; i < singleValueExtendedProperties.length(); i++) {
                try {
                    JSONObject responseValue = singleValueExtendedProperties.getJSONObject(i);
                    String responseId = responseValue.optString("id");
                    if (GraphField.getGraphId("imapUid").equals(responseId)) {
                        message.imapUid = responseValue.getLong("value");
                    } else if (GraphField.getGraphId("messageSize").equals(responseId)) {
                        message.size = responseValue.getInt("value");
                    } else if (GraphField.getGraphId("uid").equals(responseId)) {
                        message.uid = responseValue.getString("value");
                    } else if (GraphField.getGraphId("permanenturl").equals(responseId)) {
                        message.permanentUrl = responseValue.getString("value"); // always null
                    } else if (GraphField.getGraphId("lastVerbExecuted").equals(responseId)) {
                        String lastVerbExecuted = responseValue.getString("value");
                        message.answered = REPLYTOSENDER.equals(lastVerbExecuted) || REPLYTOALL.equals(lastVerbExecuted);
                        message.forwarded = FORWARD.equals(lastVerbExecuted);
                    } else if (GraphField.getGraphId("contentclass").equals(responseId)) {
                        message.contentClass = responseValue.getString("value");
                    } else if (GraphField.getGraphId("junk").equals(responseId)) {
                        message.junk = "1".equals(responseValue.getString("value"));
                    } else if (GraphField.getGraphId("flagStatus").equals(responseId)) {
                        message.flagged = "2".equals(responseValue.getString("value"));
                    } else if (GraphField.getGraphId("deleted").equals(responseId)) {
                        message.deleted = "1".equals(responseValue.getString("value"));
                    }

                } catch (JSONException e) {
                    LOGGER.warn("Error parsing json response value for message " + message.id, e);
                }
            }
        }

        JSONArray multiValueExtendedProperties = response.optJSONArray("multiValueExtendedProperties");
        if (multiValueExtendedProperties != null) {
            for (int i = 0; i < multiValueExtendedProperties.length(); i++) {
                try {
                    JSONObject responseValue = multiValueExtendedProperties.getJSONObject(i);
                    String responseId = responseValue.optString("id");
                    if (GraphField.get("keywords").getGraphId().equals(responseId)) {
                        JSONArray keywordsJsonArray = responseValue.getJSONArray("value");
                        HashSet<String> keywords = new HashSet<>();
                        for (int j = 0; j < keywordsJsonArray.length(); j++) {
                            keywords.add(keywordsJsonArray.getString(j));
                        }
                        message.keywords = StringUtil.join(keywords, ",");
                    }

                } catch (JSONException e) {
                    LOGGER.warn("Error parsing json response value for message " + message.id, e);
                }
            }
        }

        if (LOGGER.isDebugEnabled()) {
            StringBuilder buffer = new StringBuilder();
            buffer.append("Message");
            if (message.imapUid != 0) {
                buffer.append(" IMAP uid: ").append(message.imapUid);
            }
            if (message.uid != null) {
                buffer.append(" uid: ").append(message.uid);
            }
            buffer.append(" ItemId: ").append(message.id);
            LOGGER.debug(buffer.toString());
        }

        message.folderId = folderId;
        return message;
    }

    /**
     * Lightweight conversion method to avoid full string to date and back conversions.
     * Note: Duplicate from EWSEchangeSession, added nanosecond handling
     * See <a href="https://learn.microsoft.com/en-us/graph/api/resources/datetimetimezone">datetimetimezone</a>
     * @param exchangeDateValue date returned from O365
     * @return converted date
     * @throws DavMailException on error
     */
    protected static String convertDateFromExchange(String exchangeDateValue) throws DavMailException {
        // yyyy-MM-dd'T'HH:mm:ss'Z' to yyyyMMdd'T'HHmmss'Z'
        if (exchangeDateValue == null) {
            return null;
        } else {
            StringBuilder buffer = new StringBuilder();
            if (exchangeDateValue.length() >= 21 || exchangeDateValue.length() == 20 || exchangeDateValue.length() == 10) {
                for (int i = 0; i < exchangeDateValue.length(); i++) {
                    // skip '-' and ':'
                    if (i == 4 || i == 7 || i == 13 || i == 16) {
                        i++;
                    }
                    if (i == 19) {
                        // optional append Zulu tag
                        if (exchangeDateValue.endsWith("Z")) {
                            buffer.append('Z');
                        }
                        break;
                    } else {
                        buffer.append(exchangeDateValue.charAt(i));
                    }
                }
                if (exchangeDateValue.length() == 10) {
                    buffer.append("T000000Z");
                }
            } else {
                throw new DavMailException("EXCEPTION_INVALID_DATE", exchangeDateValue);
            }
            return buffer.toString();
        }
    }

    @Override
    public void updateMessage(ExchangeSession.Message message, Map<String, String> properties) throws IOException {
        try {
            GraphObject graphObject = new GraphObject(new JSONObject());
            // we have the message in the right folder, apply flags
            applyMessageProperties(graphObject, properties);
            try {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpPatch.METHOD_NAME)
                        .setMailbox(((Message) message).folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(((Message) message).id)
                        .setJsonBody(graphObject.jsonObject));
            } catch (HttpPreconditionFailedException e) {
                LOGGER.debug("Received HTTP 412 Precondition Failed");

                // this will trigger an HttpNotFoundException if message was deleted
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpGet.METHOD_NAME)
                        .setMailbox(((Message) message).folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(((Message) message).id)
                        .setSelect("id"));

                // retry once
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpPatch.METHOD_NAME)
                        .setMailbox(((Message) message).folderId.mailbox)
                        .setObjectType("messages")
                        .setObjectId(((Message) message).id)
                        .setJsonBody(graphObject.jsonObject));

            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void deleteMessage(ExchangeSession.Message message) throws IOException {
        try {
            executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpDelete.METHOD_NAME)
                    .setMailbox(((Message) message).folderId.mailbox)
                    .setObjectType("messages")
                    .setObjectId(((Message) message).id));
        } catch (HttpNotFoundException e) {
            LOGGER.debug("Ignore already deleted message " + message.getImapUid());
        } catch (HttpForbiddenException e) {
            // workaround for Graph bug using immutableid
            if (e.getMessage() != null && "ErrorCannotDeleteObject".equals(e.getCode())) {
                LOGGER.warn("Ignore already deleted message " + message.getImapUid() + " (ErrorCannotDeleteObject)");
            } else {
                throw e;
            }
        }
    }

    @Override
    protected byte[] getContent(ExchangeSession.Message message) throws IOException {
        GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(((Message) message).folderId.mailbox)
                .setObjectType("messages")
                .setObjectId(message.getPermanentId())
                .setChildType("$value")
                .setAccessToken(token.getAccessToken());

        // Load MIME content from $value endpoint
        byte[] mimeContent;
        try (
                CloseableHttpResponse response = httpClient.execute(graphRequestBuilder.build());
                InputStream inputStream = response.getEntity().getContent()
        ) {
            // wrap inputstream to log progress
            FilterInputStream filterInputStream = new FilterInputStream(inputStream) {
                int totalCount;
                int lastLogCount;

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int count = super.read(buffer, offset, length);
                    totalCount += count;
                    if (totalCount - lastLogCount > 1024 * 1024) {
                        DavGatewayTray.debug(new BundleMessage("LOG_DOWNLOAD_PROGRESS", String.valueOf(totalCount / 1024), message.getPermanentId()));
                        DavGatewayTray.switchIcon();
                        lastLogCount = totalCount;
                    }
                    /*if (count > 0 && LOGGER.isDebugEnabled()) {
                        LOGGER.debug(new String(buffer, offset, count, "UTF-8"));
                    }*/
                    return count;
                }
            };
            if (HttpClientAdapter.isGzipEncoded(response)) {
                mimeContent = IOUtil.readFully(new GZIPInputStream(filterInputStream));
            } else {
                mimeContent = IOUtil.readFully(filterInputStream);
            }
        }
        return mimeContent;
    }

    @Override
    public ExchangeSession.MessageList searchMessages(String folderName, Set<String> attributes, Condition condition) throws IOException {
        MessageList messageList = new MessageList();
        FolderId folderId = getFolderId(folderName);

        if (Settings.getBooleanProperty("davmail.graph.deltaSync", true) && condition == null) {
            messageList.deltaLink = getDeltaLink(folderId);
        }

        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectType("mailFolders")
                .setObjectId(folderId.id)
                .setChildType("messages")
                .setSelectFields(IMAP_MESSAGE_ATTRIBUTES)
                .setFilter(condition);
        int maxCount = Settings.getIntProperty("davmail.folderSizeLimit", 0);
        if (maxCount == 0) {
            maxCount = Integer.MAX_VALUE;
        }
        int pageSize = Math.min(maxCount, Settings.getIntProperty("davmail.folderFetchPageSize", PAGE_SIZE));
        // set paging to folderFetchPageSize
        httpRequestBuilder.setSizeLimit(pageSize);
        httpRequestBuilder.setMaxPageSize(pageSize);

        LOGGER.debug("searchMessages " + folderId.getMailboxName() + " " + folderName + " pageSize: " + pageSize);
        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

        while (graphIterator.hasNext() && messageList.size() < maxCount) {
            messageList.add(buildMessage(folderId, graphIterator.next()));
        }
        Collections.sort(messageList);
        return messageList;
    }

    static class AttributeCondition extends ExchangeSession.AttributeCondition {

        protected AttributeCondition(String attributeName, Operator operator, String value) {
            super(attributeName, operator, value);
        }

        protected GraphField getField() {
            GraphField fieldURI = GraphField.get(attributeName);
            // check to detect broken field mapping
            //noinspection ConstantConditions
            if (fieldURI == null) {
                throw new IllegalArgumentException("Unknown field: " + attributeName);
            }
            return fieldURI;
        }

        private String convertOperator(Operator operator) {
            if (Operator.IsEqualTo.equals(operator)) {
                return "eq";
            } else if (Operator.IsGreaterThan.equals(operator)) {
                return "gt";
            } else if (Operator.IsGreaterThanOrEqualTo.equals(operator)) {
                return "ge";
            } else if (Operator.IsLessThan.equals(operator)) {
                return "lt";
            } else if (Operator.IsLessThanOrEqualTo.equals(operator)) {
                return "le";
            } else {
                LOGGER.warn("Unsupported operator: " + operator + ", switch to equals");
                return "eq";
            }
        }

        @Override
        public void appendTo(StringBuilder buffer) {
            GraphField field = getField();
            String graphId = field.getGraphId();
            if (field.isExtended()) {
                if (field.isInternetHeaders()) {
                    // header search does not work over graph, try to match full internet headers
                    buffer.append("singleValueExtendedProperties/any(ep:ep/id eq 'String 0x007D' and contains(ep/value, '")
                            .append(attributeName).append(": ").append(StringUtil.escapeQuotes(value)).append("'))");
                } else if (field.isNumber()) {
                    // check value
                    int intValue = 0;
                    try {
                        intValue = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        // invalid value, replace with 0
                        LOGGER.warn("Invalid integer value for " + graphId + " " + value);
                    }
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and cast(ep/value, Edm.Int32) ").append(convertOperator(operator)).append(" ").append(intValue).append(")");
                } else if (Operator.Contains.equals(operator)) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and contains(ep/value,'").append(StringUtil.escapeQuotes(value)).append("'))");
                } else if (Operator.StartsWith.equals(operator)) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and startswith(ep/value,'").append(StringUtil.escapeQuotes(value)).append("'))");
                } else if (field.isBinary()) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and cast(ep/value,Edm.Binary) ").append(convertOperator(operator)).append(" binary'").append(StringUtil.escapeQuotes(value)).append("')");
                } else if (field.isDate()) {
                    // OData v4 literal: graph rejects the v3 datetimeoffset'...' syntax
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and cast(ep/value,Edm.DateTimeOffset) ").append(convertOperator(operator)).append(" ").append(StringUtil.escapeQuotes(value)).append(")");
                } else if (field.isBoolean()) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and cast(ep/value,Edm.Boolean) ").append(convertOperator(operator)).append(" ").append(value).append(")");
                } else {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphId)
                            .append("' and ep/value ").append(convertOperator(operator)).append(" '").append(StringUtil.escapeQuotes(value)).append("')");
                }
            } else if (field.isMultiValued()) {
                buffer.append(graphId).append("/any(a:a ").append(convertOperator(operator)).append(" '").append(StringUtil.escapeQuotes(value)).append("')");
            } else if ("body".equals(graphId)) {
                // only contains supported for body
                buffer.append("contains(").append(graphId).append("/content,'").append(StringUtil.escapeQuotes(value)).append("')");
            } else if (Operator.Contains.equals(operator)) {
                // search graph property
                buffer.append("contains(").append(graphId).append(",'").append(StringUtil.escapeQuotes(value)).append("')");
            } else if (Operator.StartsWith.equals(operator)) {
                buffer.append("startswith(").append(graphId).append(",'").append(StringUtil.escapeQuotes(value)).append("')");
            } else if (field.isDate() || field.isBoolean()) {
                buffer.append(graphId).append(" ").append(convertOperator(operator)).append(" ").append(value);
            } else if ("start".equals(graphId) || "end".equals(graphId) || "completedDateTime".equals(graphId)) {
                // DateTimeTimeZone fields
                buffer.append(graphId).append("/dateTime ").append(convertOperator(operator)).append(" '").append(StringUtil.escapeQuotes(value)).append("'");
            } else {
                buffer.append(graphId).append(" ").append(convertOperator(operator)).append(" '").append(StringUtil.escapeQuotes(value)).append("'");
            }
        }

        @Override
        public boolean isMatch(ExchangeSession.Contact contact) {
            return false;
        }
    }

    protected static class HeaderCondition extends AttributeCondition {

        protected HeaderCondition(String attributeName, String value) {
            super(attributeName, Operator.Contains, value);
        }

        @Override
        protected GraphField getField() {
            return new GraphField(attributeName, GraphField.DistinguishedPropertySetType.InternetHeaders, attributeName);
        }

        /**
         * Graph field internetMessageHeader is not searchable, use MAPI property PR_TRANSPORT_MESSAGE_HEADERS directly instead.
         * @param buffer search filter buffer
         */
        public void appendTo(StringBuilder buffer) {
            buffer.append("singleValueExtendedProperties/any(ep:ep/id eq 'String 0x007D' and contains(ep/value, '")
                    .append(attributeName).append(": ").append(StringUtil.escapeQuotes(value)).append("'))");
        }
    }

    protected static class IsNullCondition implements ExchangeSession.Condition, SearchExpression {
        protected final String attributeName;

        protected IsNullCondition(String attributeName) {
            this.attributeName = attributeName;
        }

        public void appendTo(StringBuilder buffer) {
            GraphField graphField = GraphField.get(attributeName);
            if (graphField.isExtended()) {
                if (graphField.isNumber()) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphField.getGraphId())
                            .append("' and cast(ep/value, Edm.Int32) eq null)");
                } else if (graphField.isBoolean()) {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphField.getGraphId())
                            .append("' and cast(ep/value, Edm.Boolean) eq null)");
                } else {
                    buffer.append("singleValueExtendedProperties/Any(ep: ep/id eq '").append(graphField.getGraphId())
                            .append("' and ep/value eq null)");
                }
            } else {
                buffer.append(graphField.getGraphId()).append(" eq null");
            }
        }

        public boolean isEmpty() {
            return false;
        }

        public boolean isMatch(ExchangeSession.Contact contact) {
            String actualValue = contact.get(attributeName);
            return actualValue == null;
        }

    }

    protected static class ExistsCondition implements ExchangeSession.Condition, SearchExpression {
        protected final String attributeName;

        protected ExistsCondition(String attributeName) {
            this.attributeName = attributeName;
        }

        public void appendTo(StringBuilder buffer) {
            buffer.append(GraphField.get(attributeName).getGraphId()).append(" ne null");
        }

        public boolean isEmpty() {
            return false;
        }

        public boolean isMatch(ExchangeSession.Contact contact) {
            String actualValue = contact.get(attributeName);
            return actualValue != null;
        }

    }


    static class MultiCondition extends ExchangeSession.MultiCondition {

        protected MultiCondition(Operator operator, Condition... conditions) {
            super(operator, conditions);
        }

        @Override
        public void appendTo(StringBuilder buffer) {
            int actualConditionCount = getActualConditionCount();
            if (actualConditionCount > 0) {
                boolean isFirst = true;
                for (Condition condition : conditions) {
                    if (condition.isEmpty()) {
                        continue;
                    }
                    if (isFirst) {
                        isFirst = false;
                    } else {
                        buffer.append(" ").append(operator.toString()).append(" ");
                    }
                    if (condition instanceof MultiCondition) {
                        buffer.append("(");
                        condition.appendTo(buffer);
                        buffer.append(")");
                    } else {
                        condition.appendTo(buffer);
                    }
                }
            }
        }
    }

    static class NotCondition extends ExchangeSession.NotCondition {

        protected NotCondition(Condition condition) {
            super(condition);
        }

        @Override
        public void appendTo(StringBuilder buffer) {
            buffer.append("not (");
            condition.appendTo(buffer);
            buffer.append(")");
        }
    }

    @Override
    public ExchangeSession.MultiCondition and(Condition... conditions) {
        return new MultiCondition(Operator.And, conditions);
    }

    @Override
    public ExchangeSession.MultiCondition or(Condition... conditions) {
        return new MultiCondition(Operator.Or, conditions);
    }

    @Override
    public Condition not(Condition condition) {
        return new NotCondition(condition);
    }

    @Override
    public Condition isEqualTo(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.IsEqualTo, value);
    }

    @Override
    public Condition isEqualTo(String attributeName, int value) {
        return new AttributeCondition(attributeName, Operator.IsEqualTo, String.valueOf(value));
    }

    @Override
    public Condition headerIsEqualTo(String headerName, String value) {
        return new HeaderCondition(headerName, value);
    }

    @Override
    public Condition gte(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.IsGreaterThanOrEqualTo, value);
    }

    @Override
    public Condition gt(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.IsGreaterThan, value);
    }

    @Override
    public Condition lt(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.IsLessThan, value);
    }

    @Override
    public Condition lte(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.IsLessThanOrEqualTo, value);
    }

    @Override
    public Condition contains(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.Contains, value);
    }

    @Override
    public Condition startsWith(String attributeName, String value) {
        return new AttributeCondition(attributeName, Operator.StartsWith, value);
    }

    @Override
    public Condition isNull(String attributeName) {
        return new IsNullCondition(attributeName);
    }

    @Override
    public Condition exists(String attributeName) {
        return new ExistsCondition(attributeName);
    }

    @Override
    public Condition isTrue(String attributeName) {
        return new AttributeCondition(attributeName, Operator.IsEqualTo, "true");
    }

    @Override
    public Condition isFalse(String attributeName) {
        return new AttributeCondition(attributeName, Operator.IsEqualTo, "false");
    }

    @Override
    public List<ExchangeSession.Folder> getSubCalendarFolders(String folderName, boolean recursive) throws IOException {
        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder();
        // search calendars, ignore condition
        httpRequestBuilder.setMethod(HttpGet.METHOD_NAME)
                .setObjectType("calendars")
                .setSelectFields(FOLDER_PROPERTIES);

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);
        List<ExchangeSession.Folder> folders = new ArrayList<>();
        while (graphIterator.hasNext()) {
            Folder folder = buildFolder(graphIterator.next());
            folder.folderPath = folder.displayName;
            if (!folder.isDefaultCalendar) {
                folders.add(folder);
            }
        }
        return folders;
    }

    @Override
    public List<ExchangeSession.Folder> getSubContactFolders(String folderPath, boolean recursive) throws IOException {
        Folder parentFolder = internalGetFolder(folderPath);

        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder();
        // search contact folders
        httpRequestBuilder.setMethod(HttpGet.METHOD_NAME)
                .setObjectType("contactFolders")
                .setObjectId(parentFolder.folderId.id)
                .setChildType("childFolders");

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);
        List<ExchangeSession.Folder> folders = new ArrayList<>();
        while (graphIterator.hasNext()) {
            Folder folder = buildFolder(graphIterator.next());
            folder.folderPath = folder.displayName;
            // contactFolders endpoint does not return folderClass, set it explicitly
            folder.folderClass = "IPF.Contact";
            folders.add(folder);
        }
        return folders;
    }

    @Override
    public List<ExchangeSession.Folder> getSubFolders(String folderPath, Condition condition, boolean recursive) throws IOException {

        List<ExchangeSession.Folder> folders = new ArrayList<>();

        appendSubFolders(folders, getSubfolderPath(folderPath), getFolderId(folderPath), condition, recursive);
        return folders;
    }

    protected void appendSubFolders(List<ExchangeSession.Folder> folders,
                                    String parentFolderPath, FolderId parentFolderId,
                                    Condition condition, boolean recursive) throws IOException {
        LOGGER.debug("appendSubFolders " + (parentFolderId.mailbox != null ? parentFolderId.mailbox : "me") + " " + parentFolderPath);

        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("mailFolders")
                .setMailbox(parentFolderId.mailbox)
                .setObjectId(parentFolderId.id)
                .setChildType("childFolders")
                .setSelectFields(FOLDER_PROPERTIES)
                .setFilter(condition);

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

        while (graphIterator.hasNext()) {
            Folder folder = buildFolder(graphIterator.next());
            folder.folderId.mailbox = parentFolderId.mailbox;
            // check parentFolder
            if (parentFolderId.id.equals(folder.folderId.parentFolderId)) {
                if (!parentFolderPath.isEmpty()) {
                    if (parentFolderPath.endsWith("/")) {
                        folder.folderPath = parentFolderPath + folder.displayName;
                    } else {
                        folder.folderPath = parentFolderPath + '/' + folder.displayName;
                    }
                } else {
                    folder.folderPath = folder.displayName;
                }
                folders.add(folder);
                if (recursive && folder.hasChildren) {
                    appendSubFolders(folders, folder.folderPath, folder.folderId, condition, true);
                }
            } else {
                LOGGER.debug("appendSubFolders skip " + folder.folderId.mailbox + " " + folder.folderId.id + " " + folder.displayName + " not a child of " + parentFolderPath);
            }
        }

    }


    @Override
    public void sendMessage(MimeMessage mimeMessage) throws IOException, MessagingException {
        // https://learn.microsoft.com/en-us/graph/api/user-sendmail
        executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpPost.METHOD_NAME)
                .setObjectType("sendMail")
                .setContentType("text/plain")
                .setMimeContent(IOUtil.encodeBase64(mimeMessage)));
    }

    public void sendMessage(byte[] byteArray) throws IOException {
        // https://learn.microsoft.com/en-us/graph/api/user-sendmail
        executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpPost.METHOD_NAME)
                .setObjectType("sendMail")
                .setContentType("text/plain")
                .setMimeContent(IOUtil.encodeBase64(byteArray)));
    }

    @Override
    public boolean refreshFolder(ExchangeSession.Folder currentFolder) throws IOException {
        // when delta sync is active, skip the ctag/count check and use delta sync directly
        Folder graphFolder = (Folder) currentFolder;
        MessageList messageList = (MessageList) messagesListMap.get(graphFolder.folderId.id);
        if (messageList != null && messageList.deltaLink != null) {
            int previousCount = currentFolder.messageCount;
            TreeMap<Long, String> previousFlagMap = currentFolder.getImapFlagMap();
            currentFolder.refreshMessages();
            // detect changes by comparing count and flags
            return currentFolder.messageCount != previousCount
                    || !previousFlagMap.equals(currentFolder.getImapFlagMap());
        } else {
            // fall back to ctag/count based refresh for non-delta folders
            return super.refreshFolder(currentFolder);
        }
    }

    @Override
    protected Folder internalGetFolder(String folderPath) throws IOException {
        FolderId folderId = getFolderId(folderPath);

        // base folder get https://graph.microsoft.com/v1.0/me/mailFolders/inbox
        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectId(folderId.id);
        if (folderId.isCalendar()) {
            httpRequestBuilder
                    .setSelectFields(FOLDER_PROPERTIES)
                    .setObjectType("calendars");
        } else if (folderId.isTask()) {
            httpRequestBuilder.setObjectType("todo/lists");
        } else if (folderId.isContact()) {
            httpRequestBuilder
                    .setSelectFields(FOLDER_PROPERTIES)
                    .setObjectType("contactFolders");
        } else {
            httpRequestBuilder
                    .setSelectFields(FOLDER_PROPERTIES)
                    .setObjectType("mailFolders");
        }

        JSONObject jsonResponse = executeJsonRequest(httpRequestBuilder);

        Folder folder = buildFolder(jsonResponse);
        folder.folderPath = folderPath;
        // ensure folder mailbox is set for shared mailbox folders
        folder.folderId.mailbox = folderId.mailbox;

        return folder;
    }

    private Folder buildFolder(JSONObject jsonResponse) throws IOException {
        try {
            Folder folder = new Folder();
            folder.folderId = new FolderId();
            folder.folderId.id = jsonResponse.getString("id");
            folder.folderId.parentFolderId = jsonResponse.optString("parentFolderId", null);
            if (folder.folderId.parentFolderId == null) {
                // calendar
                folder.displayName = StringUtil.encodeFolderName(jsonResponse.optString("name"));
                folder.isDefaultCalendar = jsonResponse.optBoolean("isDefaultCalendar");
            } else {
                String wellKnownName = wellKnownFolderMap.get(jsonResponse.optString("wellKnownName"));
                if (wellKnownName != null) {
                    // normalize display name to short constants for consistency across backends
                    folder.displayName = wellKnownName;
                    if (SPECIAL.contains(wellKnownName)) {
                        folder.setSpecialFlag(wellKnownName);
                    }
                } else {
                    folder.displayName = StringUtil.encodeFolderName(jsonResponse.getString("displayName"));
                }

                folder.messageCount = jsonResponse.optInt("totalItemCount");
                folder.unreadCount = jsonResponse.optInt("unreadItemCount");
                // fake recent value
                folder.recent = folder.unreadCount;
                // hassubs computed from childFolderCount
                folder.hasChildren = jsonResponse.optInt("childFolderCount") > 0;
            }

            // retrieve property values
            JSONArray singleValueExtendedProperties = jsonResponse.optJSONArray("singleValueExtendedProperties");
            if (singleValueExtendedProperties != null) {
                for (int i = 0; i < singleValueExtendedProperties.length(); i++) {
                    JSONObject singleValueProperty = singleValueExtendedProperties.getJSONObject(i);
                    String singleValueId = singleValueProperty.getString("id");
                    String singleValue = singleValueProperty.getString("value");
                    if (GraphField.get("folderlastmodified").getGraphId().equals(singleValueId)) {
                        folder.etag = singleValue;
                    } else if (GraphField.get("folderclass").getGraphId().equals(singleValueId)) {
                        folder.folderClass = singleValue;
                        folder.folderId.folderClass = folder.folderClass;
                    } else if (GraphField.get("uidNext").getGraphId().equals(singleValueId)) {
                        folder.uidNext = Long.parseLong(singleValue);
                    } else if (GraphField.get("ctag").getGraphId().equals(singleValueId)) {
                        folder.ctag = singleValue;
                    }

                }
            }

            return folder;
        } catch (JSONException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Compute folderId from folderName
     * @param folderPath folder name (path)
     * @return folder id
     */
    protected FolderId getFolderId(String folderPath) throws IOException {
        FolderId folderId = getFolderIdIfExists(folderPath);
        if (folderId == null) {
            throw new HttpNotFoundException("Folder '" + folderPath + "' not found");
        }
        return folderId;
    }

    /**
     * Get deltaLink on folder for delta synchronization.
     * @param folderId folder id
     * @return delta link
     * @throws IOException on error
     */
    protected String getDeltaLink(FolderId folderId) throws IOException {
        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectType("mailFolders")
                .setObjectId(folderId.id)
                .setChildType("messages")
                .setSelectFields(IMAP_MESSAGE_DELTA_ATTRIBUTES) // only fetch id
                .setAction("delta") // initiate delta sync
                .setMaxPageSize(Settings.getIntProperty("davmail.folderFetchPageSize", GraphExchangeSession.PAGE_SIZE));

        GraphExchangeSession.GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);
        // need to consume the iterator to get the delta link
        while (graphIterator.hasNext()) {
            graphIterator.next();
        }
        return graphIterator.getDeltaLink();
    }

    /**
     * Leverage delta sync to only load modified messages
     * @param messageList current messages
     * @throws IOException on error
     */
    protected void updateMessageList(FolderId folderId, MessageList messageList) throws IOException {
        LOGGER.debug("Initiate delta sync on " + folderId.getMailboxName() + " " + folderId.id);
        try {
            GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder().setMethod(HttpGet.METHOD_NAME).setUrl(messageList.deltaLink);
            GraphExchangeSession.GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);
            while (graphIterator.hasNext()) {
                JSONObject deltaMessage = graphIterator.next();

                String id = deltaMessage.getString("id");
                if (deltaMessage.has("@removed")) {
                    // message deleted
                    Message deletedMessage = removeMessageFromList(messageList, id);
                    if (deletedMessage == null) {
                        LOGGER.debug("Message " + id + " not found in message list");
                    } else {
                        LOGGER.debug("Removed message UID " + deletedMessage.imapUid+" FLAGS("+deletedMessage.getImapFlags()+") "+deletedMessage.date);
                    }
                } else {
                    // insert or update, first remove from list
                    ExchangeSession.Message currentMessage = removeMessageFromList(messageList, id);
                    // fetch new message
                    Message newMessage = getMessage(folderId, id);
                    // incomplete response (buildMessage only logs parsing errors), do not corrupt cached list
                    if (newMessage.id == null || newMessage.date == null) {
                        throw new IOException("Invalid response fetching message " + id + " during delta sync");
                    }
                    // restore imap uid
                    if (currentMessage != null && newMessage.imapUid != currentMessage.imapUid) {
                        LOGGER.debug("Restoring imapUid " + newMessage.imapUid + " -> " + currentMessage.imapUid);
                        newMessage.imapUid = currentMessage.imapUid;
                    }
                    messageList.add(newMessage);
                    if (currentMessage == null) {
                        LOGGER.debug("Inserted message UID " + newMessage.imapUid + " FLAGS (" + newMessage.getImapFlags()+") " + newMessage.date);
                    } else {
                        LOGGER.debug("Updated message UID " + newMessage.imapUid + " FLAGS (" + newMessage.getImapFlags()+") " + newMessage.date);
                    }
                }
            }
            Collections.sort(messageList);
            messageList.deltaLink = graphIterator.getDeltaLink();
            LOGGER.debug("Delta sync complete "+messageList.size()+" messages in list");
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private Message removeMessageFromList(MessageList messageList, String id) {
        Message currentMessage = null;
        for (ExchangeSession.Message message : messageList) {
            if (((GraphExchangeSession.Message) message).id.equals(id)) {
                currentMessage = (Message) message;
                messageList.remove(message);
                break;
            }
        }
        return currentMessage;
    }

    protected static final String USERS_ROOT = "/users/";
    protected static final String ARCHIVE_ROOT = "/archive/";


    private FolderId getFolderIdIfExists(String folderPath) throws IOException {
        String lowerCaseFolderPath = folderPath.toLowerCase();
        if (lowerCaseFolderPath.equals(currentMailboxPath)) {
            return getSubFolderIdIfExists(null, "");
        } else if (lowerCaseFolderPath.startsWith(currentMailboxPath + '/')) {
            return getSubFolderIdIfExists(null, folderPath.substring(currentMailboxPath.length() + 1));
        } else if (folderPath.startsWith(USERS_ROOT)) {
            int slashIndex = folderPath.indexOf('/', USERS_ROOT.length());
            String mailbox;
            String subFolderPath;
            if (slashIndex >= 0) {
                mailbox = folderPath.substring(USERS_ROOT.length(), slashIndex);
                subFolderPath = folderPath.substring(slashIndex + 1);
            } else {
                mailbox = folderPath.substring(USERS_ROOT.length());
                subFolderPath = "";
            }
            return getSubFolderIdIfExists(mailbox, subFolderPath);
        } else {
            return getSubFolderIdIfExists(null, folderPath);
        }
    }

    private FolderId getSubFolderIdIfExists(String mailbox, String folderPath) throws IOException {
        String[] folderNames;
        FolderId currentFolderId;

        if ("/public".equals(folderPath)) {
            throw new UnsupportedOperationException("public folders not supported on Graph");
        } else if ("/archive".equals(folderPath)) {
            throw new UnsupportedOperationException("archive folders not (yet) supported on Graph");
        } else if (isSubFolderOf(folderPath, PUBLIC_ROOT)) {
            throw new UnsupportedOperationException("public folders not supported on Graph");
        } else if (isSubFolderOf(folderPath, ARCHIVE_ROOT)) {
            throw new UnsupportedOperationException("archive folders not (yet) supported on Graph");
            // currentFolderId = TBD;
            // folderNames = folderPath.substring(ARCHIVE_ROOT.length()).split("/");
        } else if (isSubFolderOf(folderPath, INBOX) ||
                isSubFolderOf(folderPath, LOWER_CASE_INBOX) ||
                isSubFolderOf(folderPath, MIXED_CASE_INBOX)) {
            currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.inbox);
            folderNames = folderPath.substring(INBOX.length()).split("/");
        } else if (isSubFolderOf(folderPath, CALENDAR)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.calendar, FolderId.IPF_APPOINTMENT);
            folderNames = folderPath.substring(CALENDAR.length()).split("/");
        } else if (isSubFolderOf(folderPath, TASKS)) {
            if (mailbox == null || email.equals(mailbox)) {
                currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.tasks);
                folderNames = folderPath.substring(TASKS.length()).split("/");
            } else {
                LOGGER.warn("Shared tasks are not supported");
                return null;
            }
        } else if (isSubFolderOf(folderPath, CONTACTS)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.contacts, FolderId.IPF_CONTACT);
            folderNames = folderPath.substring(CONTACTS.length()).split("/");
        } else if (isSubFolderOf(folderPath, SENT)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.sentitems);
            folderNames = folderPath.substring(SENT.length()).split("/");
        } else if (isSubFolderOf(folderPath, DRAFTS)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.drafts);
            folderNames = folderPath.substring(DRAFTS.length()).split("/");
        } else if (isSubFolderOf(folderPath, TRASH)) {
            currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.deleteditems);
            folderNames = folderPath.substring(TRASH.length()).split("/");
        } else if (isSubFolderOf(folderPath, WellKnownFolderName.deleteditems.name())) {
            currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.deleteditems);
            folderNames = folderPath.substring(WellKnownFolderName.deleteditems.name().length()).split("/");
        } else if (isSubFolderOf(folderPath, JUNK)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.junkemail);
            folderNames = folderPath.substring(JUNK.length()).split("/");
        } else if (isSubFolderOf(folderPath, UNSENT)) {
            currentFolderId = new FolderId(mailbox, WellKnownFolderName.outbox);
            folderNames = folderPath.substring(UNSENT.length()).split("/");
        } else if (isSubFolderOf(folderPath, ARCHIVE)) {
            // mailbox Archive folder (not the /archive root): displayName may be localized, use well-known name
            currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.archive);
            folderNames = folderPath.substring(ARCHIVE.length()).split("/");
        } else {
            currentFolderId = getWellKnownFolderId(mailbox, WellKnownFolderName.msgfolderroot);
            folderNames = folderPath.split("/");
        }
        String folderClass = currentFolderId.folderClass;
        for (String folderName : folderNames) {
            if (!folderName.isEmpty()) {
                currentFolderId = getSubFolderByName(currentFolderId, folderName);
                if (currentFolderId == null) {
                    break;
                }
                currentFolderId.folderClass = folderClass;
            }
        }
        return currentFolderId;
    }

    protected Map<String, FolderId> folderIdCache = new ConcurrentHashMap<>();

    /**
     * Build folderId for well-known folders.
     * Set EWS folderClass values according to: <a href="https://learn.microsoft.com/en-us/exchange/client-developer/exchange-web-services/folders-and-items-in-ews-in-exchange">...</a>
     * @param mailbox user mailbox
     * @param wellKnownFolderName well-known value
     * @return folderId
     * @throws IOException on error
     */
    private FolderId getWellKnownFolderId(String mailbox, WellKnownFolderName wellKnownFolderName) throws IOException {
        FolderId wellKnownFolderId = null;
        if (mailbox == null && folderIdCache.containsKey(wellKnownFolderName.name())) {
            // get folder id from cache
            wellKnownFolderId = folderIdCache.get(wellKnownFolderName.name());
        } else if (wellKnownFolderName == WellKnownFolderName.tasks) {
            // retrieve folder id from todo endpoint
            GraphIterator graphIterator = executeSearchRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(mailbox)
                    .setObjectType("todo/lists"));
            while (graphIterator.hasNext()) {
                JSONObject jsonResponse = graphIterator.next();
                if (jsonResponse.optString("wellknownListName").equals("defaultList")) {
                    wellKnownFolderId = new FolderId(mailbox, jsonResponse.optString("id"), FolderId.IPF_TASK);
                }
            }
            // should not happen
            if (wellKnownFolderId == null) {
                throw new HttpNotFoundException("Folder '" + wellKnownFolderName.name() + "' not found");
            }

        } else {
            JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(mailbox)
                    .setObjectType("mailFolders")
                    .setObjectId(wellKnownFolderName.name())
                    .setSelect("id"));
            String id = jsonResponse.optString("id");
            if (id == null) {
                LOGGER.warn("Missing id on folder '" + wellKnownFolderName.name() + "'");
                // should not happen, return wellknown name as id
                id = wellKnownFolderName.name();
            }
            wellKnownFolderId = new FolderId(mailbox, id, FolderId.IPF_NOTE);
        }
        // cache folder id on personal mailbox
        if (mailbox == null && !folderIdCache.containsKey(wellKnownFolderName.name())) {
            folderIdCache.put(wellKnownFolderName.name(), wellKnownFolderId);
        }

        return wellKnownFolderId;
    }

    /**
     * Search subfolder by name, return null when no folders found
     * @param currentFolderId parent folder id
     * @param folderName child folder name
     * @return child folder id if exists
     * @throws IOException on error
     */
    protected FolderId getSubFolderByName(FolderId currentFolderId, String folderName) throws IOException {
        LOGGER.debug("getSubFolderByName " + currentFolderId.getMailboxName() + " " + folderName + " " + currentFolderId.id);
        GraphRequestBuilder httpRequestBuilder;
        if (currentFolderId.isCalendar()) {
            httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(currentFolderId.mailbox)
                    .setObjectType("calendars")
                    .setSelect("id")
                    .setFilter("name eq '" + StringUtil.escapeQuotes(StringUtil.decodeFolderName(folderName)) + "'");
        } else if (currentFolderId.isTask()) {
            httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(currentFolderId.mailbox)
                    .setObjectType("todo/lists")
                    .setSelect("id")
                    .setFilter("displayName eq '" + StringUtil.escapeQuotes(StringUtil.decodeFolderName(folderName)) + "'");
        } else {
            String objectType = "mailFolders";
            if (currentFolderId.isContact()) {
                objectType = "contactFolders";
            }
            httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(currentFolderId.mailbox)
                    .setObjectType(objectType)
                    .setObjectId(currentFolderId.id)
                    .setChildType("childFolders")
                    .setSelect("id")
                    .setFilter("displayName eq '" + StringUtil.escapeQuotes(StringUtil.decodeFolderName(folderName)) + "'");
        }

        JSONObject jsonResponse = executeJsonRequest(httpRequestBuilder);

        FolderId folderId = null;
        try {
            JSONArray values = jsonResponse.getJSONArray("value");
            if (values.length() > 0) {
                folderId = new FolderId(currentFolderId.mailbox, values.getJSONObject(0).getString("id"), currentFolderId.folderClass);
                folderId.parentFolderId = currentFolderId.id;
            }
        } catch (JSONException e) {
            throw new IOException(e.getMessage(), e);
        }

        return folderId;
    }

    private boolean isSubFolderOf(String folderPath, String baseFolder) {
        if (PUBLIC_ROOT.equals(baseFolder) || ARCHIVE_ROOT.equals(baseFolder)) {
            return folderPath.startsWith(baseFolder);
        } else {
            return folderPath.startsWith(baseFolder)
                    && (folderPath.length() == baseFolder.length() || folderPath.charAt(baseFolder.length()) == '/');
        }
    }

    @Override
    public int createFolder(String folderPath, String folderClass, Map<String, String> properties) throws IOException {
        FolderId parentFolderId;
        String folderName;
        if (folderPath.contains("/")) {
            String parentFolderPath = folderPath.substring(0, folderPath.lastIndexOf('/'));
            parentFolderId = getFolderId(parentFolderPath);
            folderName = StringUtil.decodeFolderName(folderPath.substring(folderPath.lastIndexOf('/') + 1));
        } else {
            parentFolderId = getFolderId("");
            folderName = StringUtil.decodeFolderName(folderPath);
        }

        if (FolderId.IPF_APPOINTMENT.equals(folderClass) && folderPath.startsWith("calendar/")) {
            // create calendar
            try {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpPost.METHOD_NAME)
                        .setMailbox(parentFolderId.mailbox)
                        .setObjectType("calendars")
                        .setVersion("v1.0") // does not work over beta endpoint
                        .setJsonBody(new JSONObject().put("name", folderName)));

            } catch (JSONException e) {
                throw new IOException(e);
            }
        } else {

            try {
                String objectType = "mailFolders";
                if (FolderId.IPF_CONTACT.equals(folderClass)) {
                    objectType = "contactFolders";
                }
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpPost.METHOD_NAME)
                        .setMailbox(parentFolderId.mailbox)
                        .setObjectType(objectType)
                        .setObjectId(parentFolderId.id)
                        .setChildType("childFolders")
                        .setJsonBody(new JSONObject().put("displayName", folderName)));

            } catch (JSONException e) {
                throw new IOException(e);
            }
        }

        return HttpStatus.SC_CREATED;

    }

    @Override
    public int updateFolder(String folderName, Map<String, String> properties) throws IOException {
        LOGGER.info("updateFolder not implemented");
        return 0;
    }

    @Override
    public void deleteFolder(String folderPath) throws IOException {
        FolderId folderId = getFolderIdIfExists(folderPath);
        if (folderPath.startsWith("calendar/")) {
            if (folderId != null) {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("calendars")
                        .setObjectId(folderId.id));
            }
        } else {
            if (folderId != null) {
                String objectType = "mailFolders";
                if (folderId.isContact()) {
                    objectType = "contactFolders";
                }
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType(objectType)
                        .setObjectId(folderId.id));
            }
        }

    }

    @Override
    public ExchangeSession.Message copyMessage(ExchangeSession.Message message, String targetFolder) throws IOException {
        try {
            FolderId targetFolderId = getFolderId(targetFolder);

            JSONObject response = executeJsonRequest(new GraphRequestBuilder().setMethod(HttpPost.METHOD_NAME)
                    .setMailbox(((Message) message).folderId.mailbox)
                    .setObjectType("messages")
                    .setObjectId(((Message) message).id)
                    .setChildType("copy")
                    .setJsonBody(new JSONObject().put("destinationId", targetFolderId.id)));

            return getImapUidMessage(targetFolderId, response.getString("id"));

        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override
    public ExchangeSession.Message moveMessage(ExchangeSession.Message message, String targetFolder) throws IOException {
        try {
            FolderId targetFolderId = getFolderId(targetFolder);

            JSONObject response = executeJsonRequest(new GraphRequestBuilder().setMethod(HttpPost.METHOD_NAME)
                    .setMailbox(((Message) message).folderId.mailbox)
                    .setObjectType("messages")
                    .setObjectId(((Message) message).id)
                    .setChildType("move")
                    .setJsonBody(new JSONObject().put("destinationId", targetFolderId.id)));
            return getImapUidMessage(targetFolderId, response.getString("id"));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void moveFolder(String folderPath, String targetFolderPath) throws IOException {
        FolderId folderId = getFolderId(folderPath);
        String targetFolderName;
        String targetFolderParentPath;
        if (targetFolderPath.contains("/")) {
            targetFolderParentPath = targetFolderPath.substring(0, targetFolderPath.lastIndexOf('/'));
            targetFolderName = StringUtil.decodeFolderName(targetFolderPath.substring(targetFolderPath.lastIndexOf('/') + 1));
        } else {
            targetFolderParentPath = "";
            targetFolderName = StringUtil.decodeFolderName(targetFolderPath);
        }
        FolderId targetFolderId = getFolderId(targetFolderParentPath);

        // rename
        try {
            executeJsonRequest(new GraphRequestBuilder().setMethod(HttpPatch.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("mailFolders")
                    .setObjectId(folderId.id)
                    .setJsonBody(new JSONObject().put("displayName", targetFolderName)));
        } catch (JSONException e) {
            throw new IOException(e);
        }

        try {
            executeJsonRequest(new GraphRequestBuilder().setMethod(HttpPost.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("mailFolders")
                    .setObjectId(folderId.id)
                    .setChildType("move")
                    .setJsonBody(new JSONObject().put("destinationId", targetFolderId.id)));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void moveItem(String sourcePath, String targetPath) throws IOException {
        LOGGER.info("moveItem not implemented");
    }

    @Override
    protected void moveToTrash(ExchangeSession.Message message) throws IOException {
        moveMessage(message, WellKnownFolderName.deleteditems.name());
    }


    /**
     * Common item properties, not used over Graph
     */
    protected static final Set<String> ITEM_PROPERTIES = new HashSet<>();

    protected static final HashSet<String> EVENT_REQUEST_PROPERTIES = new HashSet<>();

    static {
        EVENT_REQUEST_PROPERTIES.add("permanenturl");
        EVENT_REQUEST_PROPERTIES.add("etag");
        EVENT_REQUEST_PROPERTIES.add("displayname");
        EVENT_REQUEST_PROPERTIES.add("subject");
        EVENT_REQUEST_PROPERTIES.add("urlcompname");
        EVENT_REQUEST_PROPERTIES.add("displayto");
        EVENT_REQUEST_PROPERTIES.add("displaycc");

        EVENT_REQUEST_PROPERTIES.add("xmozlastack");
        EVENT_REQUEST_PROPERTIES.add("xmozsnoozetime");
    }

    protected static final HashSet<String> CALENDAR_ITEM_REQUEST_PROPERTIES = new HashSet<>();

    static {
        CALENDAR_ITEM_REQUEST_PROPERTIES.addAll(EVENT_REQUEST_PROPERTIES);
        CALENDAR_ITEM_REQUEST_PROPERTIES.add("ismeeting");
        CALENDAR_ITEM_REQUEST_PROPERTIES.add("myresponsetype");
    }

    @Override
    protected Set<String> getItemProperties() {
        return ITEM_PROPERTIES;
    }

    @Override
    public List<ExchangeSession.Contact> getAllContacts(String folderPath, boolean includeDistList) throws IOException {
        List<ExchangeSession.Contact> contactList = new ArrayList<>();
        if (includeDistList && isMainContactFolder(folderPath)) {
            contactList.addAll(getAllDistributionLists(folderPath));
        }
        contactList.addAll(searchContacts(folderPath, ExchangeSession.CONTACT_ATTRIBUTES, null, 0));
        return contactList;
    }

    public List<ExchangeSession.Contact> getAllDistributionLists(String folderPath) throws IOException {
        ArrayList<ExchangeSession.Contact> contactList = new ArrayList<>();
        FolderId folderId = getFolderId(folderPath);

        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectType("distributionlists")
                //.setSizeLimit(100) // override page size
                .setSelect("id,displayName,notes")
                .setExpand("members");

        LOGGER.debug("getAllDistributionLists " + folderId.getMailboxName() + "/" + folderPath + " " + httpRequestBuilder.select);

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

        while (graphIterator.hasNext()) {
            Contact contact = new Contact(new GraphObject(graphIterator.next()));
            contact.folderPath = folderPath;
            contact.folderId = folderId;
            contactList.add(contact);
        }

        return contactList;
    }

    @Override
    public List<ExchangeSession.Contact> searchContacts(String folderPath, Set<String> attributes, Condition condition, int maxCount) throws IOException {
        ArrayList<ExchangeSession.Contact> contactList = new ArrayList<>();
        FolderId folderId = getFolderId(folderPath);

        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectType("contactFolders")
                .setObjectId(folderId.id)
                .setChildType("contacts")
                .setSelectFields(CONTACT_ATTRIBUTES)
                .setSizeLimit(100) // override page size
                .setFilter(condition);
        LOGGER.debug("searchContacts " + folderId.getMailboxName() + "/" + folderPath + " " + httpRequestBuilder.select);

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

        while (graphIterator.hasNext() && (maxCount == 0 || contactList.size() < maxCount)) {
            Contact contact = new Contact(new GraphObject(graphIterator.next()));
            contact.folderPath = folderPath;
            contact.folderId = folderId;
            contactList.add(contact);
        }

        return contactList;
    }

    /**
     * Search calendar events in provided folder.
     *
     * @param folderPath Exchange folder path
     * @return list of calendar events
     * @throws IOException on error
     */
    @Override
    public List<ExchangeSession.Event> getAllEvents(String folderPath) throws IOException {
        // list events with minimal information
        List<ExchangeSession.Event> results = searchEvents(folderPath, false, getPastDelayCalendarItemCondition());

        if (!Settings.getBooleanProperty("davmail.caldavDisableTasks", false) && isMainCalendar(folderPath)) {
            // retrieve tasks from main tasks folder
            results.addAll(searchTasksOnly(folderPath));
        }

        return results;
    }

    /**
     * Override getEventMessages: inbox processing is deprecated,
     * O365 auto scheduling is always enabled, return empty list.
     * @param folderPath Exchange folder path
     * @return empty list, O365 handles inbox scheduling automatically
     * @throws IOException on error
     */
    @Override
    public List<ExchangeSession.Event> getEventMessages(String folderPath) throws IOException {
        return new ArrayList<>();
    }

    @Override
    protected Condition getCalendarItemCondition(Condition dateCondition) {
        return or(isTrue("isrecurring"),
                and(isFalse("isrecurring"), dateCondition));
    }

    /**
     * Condition to list all events: non recurring events newer than the past delay limit,
     * recurring events unless the series ended before the limit.
     * Only used to list the calendar, time range searches keep all recurring events.
     *
     * @return calendar item condition
     */
    private Condition getPastDelayCalendarItemCondition() {
        // recurrence end (PidLidClipEnd) must be after the past delay limit, no end series use a far future date
        Condition recurrenceEndCondition = getPastDelayCondition("clipend");
        if (recurrenceEndCondition == null) {
            // no past delay limit, keep all events
            return getCalendarItemCondition(null);
        }
        return or(and(isTrue("isrecurring"), recurrenceEndCondition),
                and(isFalse("isrecurring"), getPastDelayCondition("dtstart")));
    }

    /**
     * Tasks folders are no longer supported, reroute to todos.
     * @param folderPath Exchange folder path
     * @return todos as events
     * @throws IOException on error
     */
    @Override
    public List<ExchangeSession.Event> searchTasksOnly(String folderPath) throws IOException {
        ArrayList<ExchangeSession.Event> eventList = new ArrayList<>();
        String taskFolderPath = folderPath;
        if (isMainCalendar(folderPath)) {
            taskFolderPath = TASKS;
        }
        FolderId folderId = getFolderIdIfExists(taskFolderPath);

        // tasks not yet supported on shared folders
        if (folderId == null || !folderId.isTask()) {
            return eventList;
        }

        // GET /me/todo/lists/{todoTaskListId}/tasks
        GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(folderId.mailbox)
                .setObjectType("todo/lists")
                .setObjectId(folderId.id)
                .setChildType("tasks");

        // filter completed based on caldavPastDelay setting
        int caldavPastDelay = Settings.getIntProperty("davmail.caldavPastDelay");
        if (caldavPastDelay > 0) {
            // show non-completed tasks and tasks completed within the past delay window
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.DAY_OF_MONTH, -caldavPastDelay);
            httpRequestBuilder.setFilter("status ne 'completed' or completedDateTime/dateTime ge '" + formatSearchDate(cal.getTime()) + "'");
        }

        LOGGER.debug("searchTasksOnly " + folderId.getMailboxName() + " " + folderPath);

        GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

        try {

            while (graphIterator.hasNext()) {
                GraphObject graphEvent = new GraphObject(graphIterator.next());
                graphEvent.put("objecttype", FolderId.IPF_TASK);
                Event event = new Event(folderPath, folderId, graphEvent);
                eventList.add(event);
            }

        } catch (JSONException e) {
            throw new IOException(e.getMessage(), e);
        }

        return eventList;
    }

    @Override
    public List<ExchangeSession.Event> searchEvents(String folderPath, Set<String> attributes, Condition condition) throws IOException {
        return searchEvents(folderPath, true, condition);
    }

    /**
     * Graph implementation of event search, does not rely on provided attribute list.
     * Based on fullEvent flag, will just list minimal information or return full event content
     * @param folderPath folder path
     * @param fullEvent retrieve full events body
     * @param condition search condition
     * @return event list
     * @throws IOException on error
     */
    public List<ExchangeSession.Event> searchEvents(String folderPath, boolean fullEvent, Condition condition) throws IOException {
        ArrayList<ExchangeSession.Event> eventList = new ArrayList<>();
        FolderId folderId = getFolderId(folderPath);

        if (folderId.isCalendar()) {
            // /users/{id | userPrincipalName}/calendars/{id}/events
            GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("calendars")
                    .setObjectId(folderId.id)
                    .setChildType("events")
                    .setSelectFields(EVENT_LIST_ATTRIBUTES)
                    .setSizeLimit(Settings.getIntProperty("davmail.folderFetchPageSize", PAGE_SIZE))
                    .setTimezone(getVTimezone().getPropertyValue("TZID"))
                    .setFilter(condition);
            LOGGER.debug("searchEvents " + folderId.getMailboxName() + " " + folderPath);

            GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

            while (graphIterator.hasNext()) {
                GraphObject jsonEvent = new GraphObject(graphIterator.next());
                if (fullEvent) {
                    // full event requested, need to retrieve each event details, including exception occurrences
                    JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                            .setMethod(HttpGet.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("events")
                            .setObjectId(jsonEvent.optString("id"))
                            .setSelectFields(EVENT_ATTRIBUTES)
                            .setTimezone(getTimezoneId())
                    );
                    eventList.add(new Event(folderPath, folderId, new GraphObject(jsonResponse)));
                } else {
                    eventList.add(new Event(folderPath, folderId, jsonEvent));
                }
            }
        } else {
            // event messages
            GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("mailFolders")
                    .setObjectId(folderId.id)
                    .setChildType("messages")
                    .setSelectFields(IMAP_MESSAGE_ATTRIBUTES)
                    .setFilter(condition);
            LOGGER.debug("searchEventMessages " + folderId.getMailboxName() + " " + folderPath);

            GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

            while (graphIterator.hasNext()) {
                JSONObject jsonResponse = graphIterator.next();
                GraphExchangeSession.Message message = buildMessage(folderId, jsonResponse);
                LOGGER.debug("searchEventMessages " + message.contentClass + " " + message.id);
                try {
                    byte[] content = getContent(message);
                    if (content == null) {
                        throw new IOException("empty event body");
                    }
                    content = getICS(new SharedByteArrayInputStream(content));

                    Event event = new Event(folderId, content);
                    eventList.add(event);

                } catch (IOException | MessagingException e) {
                    LOGGER.warn("searchEventMessages " + message.id, e);
                }
            }
        }

        return eventList;

    }

    // TODO refactor to avoid duplicate code

    protected static final String TEXT_CALENDAR = "text/calendar";
    protected static final String APPLICATION_ICS = "application/ics";

    protected boolean isCalendarContentType(String contentType) {
        return TEXT_CALENDAR.regionMatches(true, 0, contentType, 0, TEXT_CALENDAR.length()) ||
                APPLICATION_ICS.regionMatches(true, 0, contentType, 0, APPLICATION_ICS.length());
    }

    protected MimePart getCalendarMimePart(MimeMultipart multiPart) throws IOException, MessagingException {
        MimePart bodyPart = null;
        for (int i = 0; i < multiPart.getCount(); i++) {
            String contentType = multiPart.getBodyPart(i).getContentType();
            if (isCalendarContentType(contentType)) {
                bodyPart = (MimePart) multiPart.getBodyPart(i);
                break;
            } else if (contentType.startsWith("multipart")) {
                Object content = multiPart.getBodyPart(i).getContent();
                if (content instanceof MimeMultipart) {
                    bodyPart = getCalendarMimePart((MimeMultipart) content);
                }
            }
        }

        return bodyPart;
    }

    /**
     * Load ICS content from MIME message input stream
     *
     * @param mimeInputStream mime message input stream
     * @return mime message ics attachment body
     * @throws IOException        on error
     * @throws MessagingException on error
     */
    protected byte[] getICS(InputStream mimeInputStream) throws IOException, MessagingException {
        byte[] result;
        MimeMessage mimeMessage = new MimeMessage(null, mimeInputStream);
        String[] contentClassHeader = mimeMessage.getHeader("Content-class");
        // task item, return null
        if (contentClassHeader != null && contentClassHeader.length > 0 && "urn:content-classes:task".equals(contentClassHeader[0])) {
            return null;
        }
        Object mimeBody = mimeMessage.getContent();
        MimePart bodyPart = null;
        if (mimeBody instanceof MimeMultipart) {
            bodyPart = getCalendarMimePart((MimeMultipart) mimeBody);
        } else if (isCalendarContentType(mimeMessage.getContentType())) {
            // no multipart, single body
            bodyPart = mimeMessage;
        }


        if (bodyPart != null) {
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                bodyPart.getDataHandler().writeTo(baos);
                result = baos.toByteArray();
            }
        } else {
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                mimeMessage.writeTo(baos);
                throw new DavMailException("EXCEPTION_INVALID_MESSAGE_CONTENT", new String(baos.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    @Override
    public Item getItem(String folderPath, String itemName) throws IOException {
        FolderId folderId = getFolderId(folderPath);

        if (folderId.isContact()) {
            JSONObject jsonResponse = getContactIfExists(folderId, itemName);
            if (jsonResponse != null) {
                Contact contact = new Contact(new GraphObject(jsonResponse));
                contact.folderPath = folderPath;
                contact.folderId = folderId;
                return contact;
            } else {
                throw new IOException("Item " + folderPath + " " + itemName + " not found");
            }
        } else if (folderId.isCalendar() || folderId.isTask()) {
            JSONObject jsonResponse = getEventIfExists(folderId, itemName);
            if (jsonResponse != null) {
                return new Event(folderPath, folderId, new GraphObject(jsonResponse));
            } else {
                throw new IOException("Item " + folderPath + " " + itemName + " not found");
            }
        } else {
            throw new UnsupportedOperationException("Item type " + folderId.folderClass + " not supported");
        }
    }

    @Override
    protected String convertItemNameToEML(String itemName) {
        if (itemName.endsWith(".vcf") || itemName.endsWith(".ics")) {
            return itemName.substring(0, itemName.length() - 3) + "EML";
        } else {
            return itemName;
        }
    }

    protected String convertItemNameToItemId(String itemName) {
        return itemName.substring(0, itemName.length() - 4);
    }


    protected JSONObject getEventIfExists(FolderId folderId, String itemName) throws IOException {
        String urlcompname = convertItemNameToEML(itemName);
        String itemId = null;
        if (urlcompnameToIdMap.containsKey(urlcompname)) {
            // client requested original item name, replace with item name based on item id
            urlcompname = urlcompnameToIdMap.get(urlcompname)+".EML";
        }
        if (urlcompname.startsWith("TODO.")) {
            itemId = convertItemNameToItemId(urlcompname.substring(5));
            return getTaskIfExists(folderId, itemId);
        }
        if (isItemId(urlcompname)) {
            itemId = convertItemNameToItemId(urlcompname);
        } else {
            // try to retrieve item id by urlcompname
            try {
                if (urlcompnameToIdMap.containsKey(urlcompname)) {
                    // try to fetch id from cache
                    itemId = urlcompnameToIdMap.get(urlcompname);
                } else if (folderId.isCalendar()) {
                    JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                            .setMethod(HttpGet.METHOD_NAME)
                            .setMailbox(folderId.mailbox)
                            .setObjectType("calendars")
                            .setObjectId(folderId.id)
                            .setChildType("events")
                            .setFilter(isEqualTo("urlcompname", urlcompname))
                            .setSelect("id") // retrieve id only
                    );

                    JSONArray values = jsonResponse.optJSONArray("value");
                    if (values != null && values.length() > 0) {
                        if (LOGGER.isDebugEnabled()) {
                            LOGGER.debug("Found event " + values.optJSONObject(0));
                        }
                        itemId = values.optJSONObject(0).optString("id");
                    }
                }

            } catch (HttpNotFoundException e) {
                LOGGER.debug("No event found for urlcompname " + urlcompname);
            }
        }
        // fetch item by id
        return getEventByIdIfExists(folderId, itemId);
    }

    private JSONObject getEventByICalUidIfExists(FolderId folderId, String iCalUid) throws IOException {
        if (iCalUid == null || iCalUid.isEmpty()) {
            return null;
        }
        String itemId = null;
        try {
            if (folderId.isCalendar()) {
                JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpGet.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("calendars")
                        .setObjectId(folderId.id)
                        .setChildType("events")
                        .setFilter(new AttributeCondition("iCalUid", Operator.IsEqualTo, iCalUid))
                        .setSelect("id") // retrieve id only
                );

                JSONArray values = jsonResponse.optJSONArray("value");
                if (values != null && values.length() > 0) {
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("Found event " + values.optJSONObject(0));
                    }
                    itemId = values.optJSONObject(0).optString("id");
                }
            }
        } catch (HttpNotFoundException e) {
            LOGGER.debug("No event found for iCalUid " + iCalUid);
        }

        // fetch item by id
        return getEventByIdIfExists(folderId, itemId);
    }

    protected JSONObject getEventByIdIfExists(FolderId folderId, String itemId) throws IOException {
        if (itemId != null) {
            try {
                return executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpGet.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("events")
                        .setObjectId(itemId)
                        .setSelectFields(EVENT_ATTRIBUTES)
                        .setTimezone(getTimezoneId())
                );
            } catch (HttpNotFoundException e) {

                // tasks not supported on shared folders, ignore
                if (folderId.mailbox == null) {
                    // this may be a task item
                    FolderId taskFolderId = getFolderId(TASKS);
                    try {
                        return executeJsonRequest(new GraphRequestBuilder()
                                        .setMethod(HttpGet.METHOD_NAME)
                                        .setMailbox(folderId.mailbox)
                                        .setObjectType("todo/lists")
                                        .setObjectId(taskFolderId.id)
                                        .setChildType("tasks")
                                        .setChildId(itemId)
                                //.setSelectFields(TODO_PROPERTIES) // bug on title breaks request
                        ).put("objecttype", FolderId.IPF_TASK); // mark object as task item
                    } catch (JSONException jsonException) {
                        throw new IOException(jsonException.getMessage(), jsonException);
                    }
                }
            }
        }

        return null;
    }

    private JSONObject getTaskIfExists(FolderId folderId, String itemId) throws IOException {
        // tasks not supported on shared folders, ignore
        if (folderId.mailbox == null) {
            // this may be a task item
            FolderId taskFolderId = getFolderId(TASKS);
            try {
                return executeJsonRequest(new GraphRequestBuilder()
                                .setMethod(HttpGet.METHOD_NAME)
                                .setMailbox(folderId.mailbox)
                                .setObjectType("todo/lists")
                                .setObjectId(taskFolderId.id)
                                .setChildType("tasks")
                                .setChildId(itemId)
                        //.setSelectFields(TODO_PROPERTIES) // bug on title breaks request
                ).put("objecttype", FolderId.IPF_TASK); // mark object as task item
            } catch (JSONException jsonException) {
                throw new IOException(jsonException.getMessage(), jsonException);
            }
        }
        return null;
    }

    private JSONObject getContactIfExists(FolderId folderId, String itemName) throws IOException {
        String urlcompname = convertItemNameToEML(itemName);
        if (urlcompname.startsWith("DistList.")) {
            return executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("distributionlists")
                    .setChildId(convertItemNameToItemId(itemName.substring("DistList.".length())))
                    .setSelect("displayName,notes") // notes not returned by default
                    .setExpand("members")
            );
        } else if (isItemId(urlcompname)) {
            // lookup item directly
            return executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("contactFolders")
                    .setObjectId(folderId.id)
                    .setChildType("contacts")
                    .setChildId(convertItemNameToItemId(itemName))
                    .setSelectFields(CONTACT_ATTRIBUTES)
            );

        } else {
            JSONObject jsonResponse = executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("contactFolders")
                    .setObjectId(folderId.id)
                    .setChildType("contacts")
                    .setFilter(isEqualTo("urlcompname", urlcompname))
                    .setSelectFields(CONTACT_ATTRIBUTES)
            );
            // need at least one value
            JSONArray values = jsonResponse.optJSONArray("value");
            if (values != null && values.length() > 0) {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("Found contact " + values.optJSONObject(0));
                }
                return values.optJSONObject(0);
            }
        }
        return null;
    }

    protected JSONObject getDistListIfExists(FolderId folderId, String itemName) throws IOException {
        String urlcompname = convertItemNameToEML(itemName);
        if (urlcompname.startsWith("DistList.")) {
            return executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("distributionlists")
                    .setChildId(convertItemNameToItemId(urlcompname.substring("DistList.".length())))
                    .setExpand("members")
            );
        } else if (isItemId(urlcompname)) {
            // lookup item directly
            return executeJsonRequest(new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setMailbox(folderId.mailbox)
                    .setObjectType("distributionlists")
                    .setChildId(convertItemNameToItemId(itemName))
                    .setExpand("members")
            );

        }
        return null;
    }

    @Override
    public ContactPhoto getContactPhoto(ExchangeSession.Contact contact) throws IOException {
        // don't fetch if haspicture flag is false
        if ("false".equals(contact.get("haspicture"))) {
            return null;
        }
        GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setMailbox(((Contact) contact).folderId.mailbox)
                .setObjectType("contactFolders")
                .setObjectId(((Contact) contact).folderId.id)
                .setChildType("contacts")
                .setChildId(((Contact) contact).id)
                .setChildSuffix("photo/$value")
                .setAccessToken(token.getAccessToken());

        byte[] contactPhotoBytes;
        try (
                CloseableHttpResponse response = httpClient.execute(graphRequestBuilder.build());
                InputStream inputStream = response.getEntity().getContent()
        ) {
            if (response.getStatusLine().getStatusCode() == HttpStatus.SC_BAD_REQUEST) {
                throw new IOException("Unable to fetch photo" + response.getStatusLine().getReasonPhrase());
            }
            if (HttpClientAdapter.isGzipEncoded(response)) {
                contactPhotoBytes = IOUtil.readFully(new GZIPInputStream(inputStream));
            } else {
                contactPhotoBytes = IOUtil.readFully(inputStream);
            }
        }
        ContactPhoto contactPhoto = new ContactPhoto();
        contactPhoto.contentType = "image/jpeg";
        contactPhoto.content = IOUtil.encodeBase64AsString(contactPhotoBytes);

        return contactPhoto;
    }

    @Override
    public void deleteItem(String folderPath, String itemName) throws IOException {
        Item item = getItem(folderPath, itemName);
        if (item instanceof GraphExchangeSession.Contact) {
            Contact contact = (Contact) item;
            FolderId folderId = contact.folderId;
            if (contact.getName() != null && contact.getName().startsWith("DistList.")) {
                // delete distribution list
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("distributionlists")
                        .setObjectId(contact.id)
                );
            } else {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("contactFolders")
                        .setObjectId(folderId.id)
                        .setChildType("contacts")
                        .setChildId(contact.id)
                );
            }
        } else if (item instanceof GraphExchangeSession.Event) {
            FolderId folderId = ((Event) item).folderId;

            if (folderId.isCalendar()) {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("events")
                        .setObjectId(((Event) item).id));
            } else {
                executeJsonRequest(new GraphRequestBuilder()
                        .setMethod(HttpDelete.METHOD_NAME)
                        .setMailbox(folderId.mailbox)
                        .setObjectType("todo/lists")
                        .setObjectId(folderId.id)
                        .setChildType("tasks")
                        .setChildId(((Event) item).id)
                );
            }
        }
    }

    @Override
    public void processItem(String folderPath, String itemName) throws IOException {
        // TODO mark event messages in inbox processed
    }

    @Override
    public int sendEvent(String icsBody) throws IOException {
        String itemName = UUID.randomUUID() + ".EML";
        byte[] mimeContent = new GraphExchangeSession.Event(DRAFTS, itemName, "urn:content-classes:calendarmessage", icsBody, null, null).createMimeContent();
        if (mimeContent == null) {
            // no recipients, cancel
            return HttpStatus.SC_NO_CONTENT;
        } else {
            sendMessage(mimeContent);
            return HttpStatus.SC_OK;
        }
    }

    @Override
    protected Contact buildContact(String folderPath, String itemName, Map<String, String> properties, String etag, String noneMatch) throws IOException {
        return new Contact(folderPath, itemName, properties, StringUtil.removeQuotes(etag), noneMatch);
    }

    @Override
    protected ItemResult internalCreateOrUpdateEvent(String folderPath, String itemName, String contentClass, String icsBody, String etag, String noneMatch) throws IOException {
        return new Event(folderPath, itemName, contentClass, icsBody, StringUtil.removeQuotes(etag), noneMatch).createOrUpdate();
    }

    @Override
    public boolean isSharedFolder(String folderPath) {
        return folderPath.startsWith("/") && !folderPath.toLowerCase().startsWith(currentMailboxPath);
    }

    @Override
    public boolean isMainCalendar(String folderPath) throws IOException {
        FolderId folderId = getFolderIdIfExists(folderPath);
        return folderId != null && !folderId.isShared() && folderId.parentFolderId == null && WellKnownFolderName.calendar.name().equals(folderId.id);
    }

    public boolean isMainContactFolder(String folderPath) throws IOException {
        FolderId folderId = getFolderIdIfExists(folderPath);
        return folderId != null && !folderId.isShared() && folderId.parentFolderId == null && WellKnownFolderName.contacts.name().equals(folderId.id);
    }

    @Override
    protected String getCalendarEmail(String folderPath) throws IOException {
        FolderId folderId = getFolderId(folderPath);
        if (folderId.mailbox == null) {
            return email;
        } else {
            return folderId.mailbox;
        }
    }

    /**
     * Map people attributes to LDAP
     */
    public static final HashMap<String, String> GALFIND_ATTRIBUTE_MAP = new HashMap<>();

    static {
        GALFIND_ATTRIBUTE_MAP.put("id", "uid"); // use id as uid

        GALFIND_ATTRIBUTE_MAP.put("displayName", "cn"); // common name
        GALFIND_ATTRIBUTE_MAP.put("surname", "sn");
        GALFIND_ATTRIBUTE_MAP.put("givenName", "givenname");
        GALFIND_ATTRIBUTE_MAP.put("personNotes", "description"); // map personNotes to description

        GALFIND_ATTRIBUTE_MAP.put("companyName", "company"); // company or o
        GALFIND_ATTRIBUTE_MAP.put("profession", "profession");
        GALFIND_ATTRIBUTE_MAP.put("title", "title");
        GALFIND_ATTRIBUTE_MAP.put("department", "department");
        GALFIND_ATTRIBUTE_MAP.put("officeLocation", "location");

        GALFIND_ATTRIBUTE_MAP.put("birthday", "birthday"); // TODO may have to convert value

        GALFIND_ATTRIBUTE_MAP.put("yomiCompany", "yomicompany");

        GALFIND_ATTRIBUTE_MAP.put("mailboxType", "mailboxtype");
        GALFIND_ATTRIBUTE_MAP.put("personType", "persontype");
        GALFIND_ATTRIBUTE_MAP.put("userPrincipalName", "userprincipalname"); // for Active Directory / EntraID entries
        GALFIND_ATTRIBUTE_MAP.put("isFavorite", "isfavorite");
    }


    protected GraphExchangeSession.Contact buildGalfindContact(JSONObject response) {
        GraphExchangeSession.Contact contact = new GraphExchangeSession.Contact();
        contact.setName(response.optString("id"));
        contact.put("imapUid", response.optString("id"));
        contact.put("uid", response.optString("id"));
        @SuppressWarnings("unchecked")
        Iterator<String> keysIterator = response.keys();
        while (keysIterator.hasNext()) {
            String key = keysIterator.next();
            String attributeName = key;
            // special handling for email addresses
            if ("emailAddresses".equals(key)) {
                JSONArray emailAddresses = response.optJSONArray("emailAddresses");
                if (emailAddresses != null) {
                    for (int i = 0; i < 3; i++) {
                        if (emailAddresses.length() > i) {
                            contact.put("smtpemail" + (i + 1), emailAddresses.optJSONObject(i).optString("address"));
                        }
                    }
                }
                // map phone numbers
            } else if ("phones".equals(key)) {
                JSONArray phones = response.optJSONArray("phones");
                if (phones != null) {
                    for (int i = 0; i < phones.length(); i++) {
                        String phoneType = phones.optJSONObject(i).optString("type");
                        String phoneNumber = phones.optJSONObject(i).optString("number");
                        if ("business".equals(phoneType)) {
                            contact.put("telephoneNumber", phoneNumber);
                        } else if ("mobile".equals(phoneType)) {
                            contact.put("mobile", phoneNumber);
                        } else if ("home".equals(phoneType)) {
                            contact.put("homePhone", phoneNumber);
                        } else {
                            LOGGER.debug("Unknown phoneType " + phoneType);
                            contact.put(phoneType + "Phone", phoneNumber);
                        }
                    }
                }
            } else if ("sources".equals(key)) {
                JSONArray sources = response.optJSONArray("sources");
                if (sources != null && sources.length() > 0) {
                    String sourceType = sources.optJSONObject(0).optString("type");
                    contact.put("sourceType", sourceType);
                }
            } else {
                if (GALFIND_ATTRIBUTE_MAP.get(key) != null) {
                    attributeName = GALFIND_ATTRIBUTE_MAP.get(key);
                } else {
                    LOGGER.debug("Unknown attribute " + attributeName);
                }

                String attributeValue = response.optString(key);
                if (attributeValue != null) {
                    contact.put(attributeName, attributeValue);
                }
            }
        }
        return contact;
    }

    @Override
    public boolean supportsPeopleSearch() {
        return true;
    }

    @Override
    public Map<String, ExchangeSession.Contact> galFind(Condition condition, Set<String> returningAttributes, int sizeLimit) throws IOException {
        Map<String, ExchangeSession.Contact> contacts = new HashMap<>();

        // poor implementation of search filter based on people endpoint limitations
        String search = null;
        String id = null;
        if (condition instanceof AttributeCondition) {
            if ("imapUid".equals(((AttributeCondition) condition).getAttributeName())) {
                id = ((AttributeCondition) condition).getValue();
            } else {
                String value = ((AttributeCondition) condition).getValue();
                // empty or null search means broad people query (no $search param)
                search = (value != null && !value.isEmpty()) ? value : null;
            }
        }

        if (id != null) {

            // lookup by id only if this is actually an id
            if (id.length() == 36) {
                GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                        .setMethod(HttpGet.METHOD_NAME)
                        .addHeader("X-PeopleQuery-QuerySources", "Mailbox,Directory")
                        .setObjectType("people")
                        .setObjectId(id);
                JSONObject peopleObject = null;

                try {
                    peopleObject = executeJsonRequest(httpRequestBuilder);
                } catch (HttpNotFoundException e) {
                    LOGGER.warn("No person found for id " + id);
                }

                if (peopleObject != null) {
                    Contact contact = buildGalfindContact(peopleObject);

                    contacts.put(contact.getName().toLowerCase(), contact);
                    LOGGER.debug("found user " + contact.getName());
                }
            }

        } else {
            // X-PeopleQuery-QuerySources can be Mailbox, Directory or both, Mailbox already returned by searchContacts
            GraphRequestBuilder httpRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .addHeader("X-PeopleQuery-QuerySources", "Directory")
                    .setObjectType("people")
                    .setSearch(search)
                    .setSizeLimit(sizeLimit);
            LOGGER.debug("search users");
            GraphIterator graphIterator = executeSearchRequest(httpRequestBuilder);

            while (graphIterator.hasNext() && contacts.size() < sizeLimit) {
                Contact contact = buildGalfindContact(graphIterator.next());
                contacts.put(contact.getName().toLowerCase(), contact);
                LOGGER.debug("found user " + contact.getName());
            }
        }

        return contacts;
    }

    @Override
    protected String getFreeBusyData(String attendee, String start, String end, int interval) throws IOException {
        // https://learn.microsoft.com/en-us/graph/outlook-get-free-busy-schedule
        // POST /me/calendar/getschedule
        String fbdata = null;
        JSONObject jsonBody = new JSONObject();
        try {
            String timeZone = getVTimezone().getPropertyValue("TZID");
            jsonBody.put("Schedules", new JSONArray().put(attendee));
            jsonBody.put("StartTime", new JSONObject().put("dateTime", start).put("timeZone", timeZone));
            jsonBody.put("EndTime", new JSONObject().put("dateTime", end).put("timeZone", timeZone));
            jsonBody.put("availabilityViewInterval", interval);

            GraphObject graphResponse = executeGraphRequest(new GraphRequestBuilder()
                    .setMethod(HttpPost.METHOD_NAME)
                    .setObjectType("calendar")
                    .setAction("getschedule")
                    .setJsonBody(jsonBody));
            JSONArray value = graphResponse.optJSONArray("value");
            if (value != null && value.length() > 0) {
                fbdata = value.getJSONObject(0).optString("availabilityView", null);
            }
        } catch (JSONException e) {
            throw new IOException(e.getMessage(), e);
        }
        return fbdata;
    }

    @Override
    protected void loadVtimezone() {
        try {
            // default from Davmail settings
            String timezoneId = Settings.getProperty("davmail.timezoneId", null);
            // use timezone from mailbox
            if (timezoneId == null) {
                try {
                    timezoneId = getMailboxSettings().optString("timeZone", null);
                } catch (HttpForbiddenException e) {
                    LOGGER.warn("token does not grant MailboxSettings.Read");
                }
            }
            // last failover: use GMT
            if (timezoneId == null) {
                LOGGER.warn("Unable to get user timezone, using GMT Standard Time. Set davmail.timezoneId setting to override this.");
                timezoneId = "GMT Standard Time";
            }
            this.vTimezone = getVTimezone(timezoneId);

        } catch (IOException | MissingResourceException e) {
            LOGGER.warn("Unable to get VTIMEZONE info: " + e, e);
        }
    }

    private VObject getVTimezone(String timezoneId) {
        String vTimeZone = DateUtil.getVTimeZone(timezoneId);
        if (vTimeZone != null) {
            try {
                return new VObject(vTimeZone);
            } catch (IOException e) {
                LOGGER.warn("Unable to get VTIMEZONE: " + e, e);
            }
        }
        // unsupported timezone, return UTC timezone
        return getVTimezone("UTC");
    }

    private JSONObject getMailboxSettings() throws IOException {
        return executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("mailboxSettings"));
    }

    /**
     * Retrieve the Windows timezone aliases supported by the server via the Graph
     * {@code /me/outlook/supportedTimeZones} endpoint. The returned alias is the Windows
     * TimeZoneId (e.g. "Manitoba Standard Time"), i.e. the key used in DavMail timezone tables.
     *
     * @return list of supported Windows timezone aliases
     * @throws IOException on error
     */
    public List<String> getSupportedTimeZones() throws IOException {
        List<String> aliases = new ArrayList<>();
        JSONObject response = executeJsonRequest(new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("outlook/supportedTimeZones"));
        if (response != null) {
            JSONArray values = response.optJSONArray("value");
            if (values != null) {
                for (int i = 0; i < values.length(); i++) {
                    JSONObject timeZone = values.optJSONObject(i);
                    if (timeZone != null) {
                        String alias = timeZone.optString("alias", null);
                        if (alias != null) {
                            aliases.add(alias);
                        }
                    }
                }
            }
        }
        return aliases;
    }

    protected class GraphIterator {

        private int count = 0;
        private JSONObject jsonObject;
        private JSONArray values;
        private String nextLink;
        private String deltaLink;
        private int index;

        public GraphIterator(JSONObject jsonObject) throws JSONException {
            this.jsonObject = jsonObject;
            nextLink = fixNextLink(jsonObject.optString("@odata.nextLink", null));
            deltaLink = jsonObject.optString("@odata.deltaLink", null);
            values = jsonObject.optJSONArray("value");
        }

        public boolean hasNext() throws IOException {
            if (values != null && index < values.length()) {
                return true;
            } else if (nextLink != null) {
                fetchNextPage();
                return values != null && values.length() > 0;
            } else {
                return false;
            }
        }

        public String getDeltaLink() {
            return deltaLink;
        }

        public JSONObject next() throws IOException {
            if (values == null || !hasNext()) {
                throw new NoSuchElementException();
            }
            count++;
            try {
                return values.getJSONObject(index++);
            } catch (JSONException e) {
                throw new IOException(e.getMessage(), e);
            }
        }

        private void fetchNextPage() throws IOException {
            LOGGER.debug("fetchNextPage " + count);
            GraphRequestBuilder graphRequestBuilder = new GraphRequestBuilder()
                    .setMethod(HttpGet.METHOD_NAME)
                    .setUrl(nextLink);

            // set paging to folderFetchPageSize
            graphRequestBuilder.setMaxPageSize(Settings.getIntProperty("davmail.folderFetchPageSize", PAGE_SIZE));

            jsonObject = executeJsonRequest(graphRequestBuilder);
            nextLink = fixNextLink(jsonObject.optString("@odata.nextLink", null));
            deltaLink = jsonObject.optString("@odata.deltaLink", null);
            // workaround for people search bug
            if (nextLink != null && nextLink.endsWith("skip=0")) {
                nextLink = null;
            }
            values = jsonObject.optJSONArray("value");
            index = 0;
        }

        /**
         * Workaround for bug on the distribution list beta endpoint
         * @param nextLink paging next link
         * @return fixed link
         */
        private String fixNextLink(String nextLink) {
            if (nextLink != null && nextLink.contains("/PersonalDistributionLists?")) {
                nextLink = nextLink.replace("/PersonalDistributionLists?", "/distributionLists?");
            }
            return nextLink;
        }

    }

    protected GraphIterator executeSearchRequest(GraphRequestBuilder httpRequestBuilder) throws IOException {
        try {
            return new GraphIterator(executeJsonRequest(httpRequestBuilder));
        } catch (JSONException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private static final int MAX_RETRIES = 10;

    private JSONObject executeJsonRequest(GraphRequestBuilder httpRequestBuilder) throws IOException {
        JSONObject jsonResponse = null;
        boolean isThrottled;
        int retryCount = 0;
        do {
            HttpRequestBase request = httpRequestBuilder
                    .setAccessToken(token.getAccessToken())
                    .build();

            // DEBUG only, disable gzip encoding
            //request.setHeader("Accept-Encoding", "");
            try (
                    CloseableHttpResponse response = httpClient.execute(request)
            ) {
                if (response.getStatusLine().getStatusCode() == HttpStatus.SC_BAD_REQUEST) {
                    LOGGER.warn(response.getStatusLine());
                }
                isThrottled = handleThrottling(request, response);
                if (isThrottled) {
                    retryCount++;
                } else {
                    jsonResponse = new JsonResponseHandler().handleResponse(response);
                }
            }
        } while (isThrottled && retryCount < MAX_RETRIES);
        if (isThrottled) {
            throw new HttpServerErrorException("Throttled and retry count exceeded");
        }
        return jsonResponse;
    }


    /**
     * Execute graph request and wrap response in a graph object
     * @param httpRequestBuilder request builder
     * @return returned graph object
     * @throws IOException on error
     */
    GraphObject executeGraphRequest(GraphRequestBuilder httpRequestBuilder) throws IOException {
        GraphObject graphObject = null;
        boolean isThrottled;
        int retryCount = 0;
        do {
            HttpRequestBase request = httpRequestBuilder
                    .setAccessToken(token.getAccessToken())
                    .build();

            // DEBUG only, disable gzip encoding
            //request.setHeader("Accept-Encoding", "");
            try (
                    CloseableHttpResponse response = httpClient.execute(request)
            ) {
                if (response.getStatusLine().getStatusCode() == HttpStatus.SC_BAD_REQUEST) {
                    LOGGER.warn("Request returned " + response.getStatusLine());
                }
                isThrottled = handleThrottling(request, response);
                if (isThrottled) {
                    retryCount++;
                } else {
                    graphObject = new GraphObject(new JsonResponseHandler().handleResponse(response));
                    graphObject.statusCode = response.getStatusLine().getStatusCode();
                }
            }
        } while (isThrottled && retryCount < MAX_RETRIES);
        if (isThrottled) {
            throw new HttpServerErrorException("Throttled and retry count exceeded");
        }
        return graphObject;
    }

    /**
     * Detect throttling and wait according to Retry-After header.
     * Only retry non-idempotent methods (POST, PATCH, DELETE) on 429 (throttling),
     * not on 502/503/504 which may have partially processed the request.
     * See <a href="https://learn.microsoft.com/en-us/graph/throttling">https://learn.microsoft.com/en-us/graph/throttling</a>
     * @param request  HTTP request
     * @param response HTTP response
     * @return true if throttled, false otherwise
     */
    private boolean handleThrottling(HttpRequestBase request, CloseableHttpResponse response) {
        long retryDelay = 0;
        int statusCode = response.getStatusLine().getStatusCode();
        boolean isIdempotent = HttpGet.METHOD_NAME.equals(request.getMethod());
        if (statusCode == HttpStatus.SC_TOO_MANY_REQUESTS) {
            LOGGER.info("Detected throttling " + response.getStatusLine());
            Header retryAfter = response.getFirstHeader("Retry-After");
            if (retryAfter != null) {
                try {
                    retryDelay = Long.parseLong(retryAfter.getValue()) + 1;
                } catch (NumberFormatException e) {
                    LOGGER.debug("Unable to parse Retry-After value: " + retryAfter.getValue() + ", using default delay");
                    retryDelay = 10;
                }
            } else {
                retryDelay = 10;
            }
            waitRetryDelay(retryDelay);
        } else if (isIdempotent && (statusCode == HttpStatus.SC_SERVICE_UNAVAILABLE
                || statusCode == HttpStatus.SC_BAD_GATEWAY
                || statusCode == HttpStatus.SC_GATEWAY_TIMEOUT)) {
            LOGGER.info("Detected graph request error, waiting to retry " + response.getStatusLine());
            retryDelay = 10;
            waitRetryDelay(retryDelay);
        }
        return retryDelay > 0;
    }

    private void waitRetryDelay(long retryDelay) {
        // add random jitter to avoid thundering herd on concurrent retries
        long jitterMillis = (long) (retryDelay * 200 * Math.random());
        long delayMillis = retryDelay * 1000L + jitterMillis;
        LOGGER.debug("Waiting " + delayMillis + " ms to retry request");
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final Pattern BASE64_EML_PATTERN = Pattern.compile("^([A-Za-z0-9\\-_]{4})*([A-Za-z0-9\\-_]{4}|[A-Za-z0-9\\-_]{3}=|[A-Za-z0-9\\-_]{2}==)\\.EML$");

    /**
     * Check if itemName is long and base64 encoded.
     * User-generated item names are usually short
     *
     * @param itemName item name
     * @return true if itemName is an EWS item id
     */
    protected static boolean isItemId(String itemName) {
        // Length 72 for immutableId, 140 for classic id
        return (itemName.length() >= 140 || itemName.length() == 72)
                // the item name is base64url
                && BASE64_EML_PATTERN.matcher(itemName).matches()
                && itemName.indexOf(' ') < 0;
    }

}
