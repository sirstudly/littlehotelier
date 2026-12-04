// ==UserScript==
// @name         Cloudbeds Display Prepaid Extras
// @namespace    http://cloudbeds.com/
// @version      0.2
// @updateURL    https://raw.githubusercontent.com/sirstudly/littlehotelier/refs/heads/master/scripts/tampermonkey/CloudbedsDisplayPrepaidExtras.js
// @downloadURL  https://raw.githubusercontent.com/sirstudly/littlehotelier/refs/heads/master/scripts/tampermonkey/CloudbedsDisplayPrepaidExtras.js
// @description  Show prepaid folio extras (products/add-ons) below the reservation guest name.
// @author       RONBOT
// @match        https://hotels.cloudbeds.com/connect/*
// @match        https://macbackpackers.cloudbeds.com/connect/*
// @require      https://raw.githubusercontent.com/sirstudly/littlehotelier/refs/heads/master/scripts/tampermonkey/cloudbeds-core.js
// @grant        unsafeWindow
// @run-at       document-start
// ==/UserScript==

(function () {
    'use strict';

    var CB = window.CB;
    var pageWindow = (typeof unsafeWindow !== 'undefined') ? unsafeWindow : window;

    var MSG_ATTR = 'data-cb-prepaid-extras';
    var GUEST_REG_ATTR = 'data-cb-guest-reg-status';
    var MSG_STYLE = 'display: block; margin-top: 4px; margin-left: 12px; font-weight: bold; color: #6d4aff;';
    var DATA_EVENT = 'cb:prepaid-extras-data';

    // Minimal options body matching CloudbedsJsonRequestFactory.createGetTransactionsByReservationRequest
    var TXN_OPTIONS = JSON.stringify({
        filters: {
            from: '',
            to: '',
            filter: '',
            user: 'all',
            posted: ['1'],
            description: []
        },
        group: { main: '', sub: '' },
        sort: { column: 'datetime_transaction', order: 'desc' },
        loaded_filter: 1
    });

    // reservationId -> status message string (null/undefined = none / not loaded)
    var cache = {};
    // reservationId -> true while a proactive fetch is in flight
    var fetchInFlight = {};

    var keepAliveObserver = null;
    var keepAliveReservationId = null;
    var pendingTitleWaitId = null;

    function parseJsonResponse(text) {
        try {
            return JSON.parse(text);
        } catch (e) {
            return null;
        }
    }

    function bookingIdFromUrl(url) {
        var match = /[?&]booking(?:Id|_id)=(\d+)/.exec(String(url || ''));
        return match ? match[1] : null;
    }

    function bookingIdFromFormBody(body) {
        if (!body || typeof body !== 'string') { return null; }
        var match = /(?:^|&)(?:bookingId|booking_id)=(\d+)/.exec(body);
        return match ? match[1] : null;
    }

    function isTransactionsByReservationUrl(url) {
        return /\/connect\/reports\/transactions_by_reservation(?:\?|$)/.test(url) ||
            /\/reports\/transactions_by_reservation(?:\?|$)/.test(url);
    }

    function isVoided(record) {
        if (!record) { return true; }
        if (record.void === true || record.void === 1 || record.void === '1') { return true; }
        if (record.is_deleted === true || record.is_deleted === 1 || record.is_deleted === '1') {
            return true;
        }
        return false;
    }

    function recordQty(record) {
        var qty = Number(record && record.qty);
        if (!isFinite(qty) || qty <= 0) { qty = 1; }
        return qty;
    }

    // Aggregate non-voided product/addon lines by description.
    // Returns message string, or null when there are no prepaid extras.
    function buildMessage(records) {
        if (!Array.isArray(records)) { return null; }

        var totals = {};
        var order = [];
        for (var i = 0; i < records.length; i++) {
            var rec = records[i];
            if (!rec) { continue; }
            var type = String(rec.type || '').toLowerCase();
            if (type !== 'product' && type !== 'addon') { continue; }
            if (isVoided(rec)) { continue; }

            var desc = String(rec.description || '').trim();
            if (!desc) { continue; }

            if (!Object.prototype.hasOwnProperty.call(totals, desc)) {
                totals[desc] = 0;
                order.push(desc);
            }
            totals[desc] += recordQty(rec);
        }

        if (!order.length) { return null; }

        var parts = order.map(function (desc) {
            return desc + ' ×' + totals[desc];
        });
        return 'Prepaid extras: ' + parts.join(', ');
    }

    function applyRecords(reservationId, records) {
        if (!reservationId) { return; }
        reservationId = String(reservationId);
        var message = buildMessage(records);
        if (message) {
            cache[reservationId] = message;
        } else {
            delete cache[reservationId];
            clearMessage();
        }
        window.dispatchEvent(new CustomEvent(DATA_EVENT, {
            detail: { reservationId: reservationId }
        }));
        if (message) {
            scheduleInject(reservationId);
        } else if (String(keepAliveReservationId) === reservationId) {
            stopKeepAliveObserver();
        }
    }

    function handleTransactionsPayload(payload, bookingId) {
        if (!payload || typeof payload !== 'object') { return; }
        var records = Array.isArray(payload.records) ? payload.records : null;
        if (!records) { return; }
        if (!bookingId && records[0] && records[0].reservation_id != null) {
            bookingId = records[0].reservation_id;
        }
        if (!bookingId) { return; }
        applyRecords(bookingId, records);
    }

    function installXhrHook() {
        if (pageWindow.__cbPrepaidExtrasXhrHooked) { return; }
        pageWindow.__cbPrepaidExtrasXhrHooked = true;

        var XHR = pageWindow.XMLHttpRequest;
        if (!XHR || !XHR.prototype) { return; }

        var originalOpen = XHR.prototype.open;
        var originalSend = XHR.prototype.send;

        XHR.prototype.open = function (method, url) {
            try {
                this.__cbPrepaidExtrasUrl = url == null ? '' : String(url);
            } catch (e) {
                this.__cbPrepaidExtrasUrl = '';
            }
            return originalOpen.apply(this, arguments);
        };

        XHR.prototype.send = function (body) {
            var xhr = this;
            var url = xhr.__cbPrepaidExtrasUrl || '';
            var bookingId = bookingIdFromUrl(url) || bookingIdFromFormBody(body);

            if (isTransactionsByReservationUrl(url)) {
                xhr.addEventListener('load', function () {
                    if (xhr.status < 200 || xhr.status >= 300) { return; }
                    var payload = parseJsonResponse(xhr.responseText);
                    if (payload) {
                        handleTransactionsPayload(payload, bookingId);
                    } else {
                        console.error('[CB:prepaid-extras] failed to parse transactions_by_reservation');
                    }
                });
            }
            return originalSend.apply(this, arguments);
        };
    }

    function fetchTransactions(reservationId, propertyId) {
        reservationId = String(reservationId);
        if (cache[reservationId]) { return Promise.resolve(cache[reservationId]); }
        if (fetchInFlight[reservationId]) {
            return waitForCache(reservationId);
        }
        if (!propertyId) {
            console.warn('[CB:prepaid-extras] missing propertyId for', reservationId);
            return Promise.resolve(null);
        }

        fetchInFlight[reservationId] = true;

        var body =
            'booking_id=' + encodeURIComponent(reservationId) +
            '&options=' + encodeURIComponent(TXN_OPTIONS) +
            '&suppress_client_errors=true' +
            '&property_id=' + encodeURIComponent(propertyId) +
            '&group_id=' + encodeURIComponent(propertyId) +
            '&is_bp_setup_completed=1';

        return pageWindow.fetch('/connect/reports/transactions_by_reservation', {
            method: 'POST',
            credentials: 'include',
            headers: {
                'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8',
                'Accept': 'application/json, text/javascript, */*; q=0.01',
                'X-Requested-With': 'XMLHttpRequest'
            },
            body: body
        }).then(function (response) {
            if (!response.ok) {
                throw new Error('HTTP ' + response.status);
            }
            return response.json();
        }).then(function (payload) {
            handleTransactionsPayload(payload, reservationId);
            return cache[reservationId] || null;
        }).catch(function (err) {
            console.error('[CB:prepaid-extras] fetch failed', err);
            return null;
        }).then(function (message) {
            delete fetchInFlight[reservationId];
            return message;
        });
    }

    function clearMessage() {
        document.querySelectorAll('[' + MSG_ATTR + ']').forEach(function (el) {
            el.remove();
        });
    }

    function insertAnchor(h3) {
        if (!h3 || !h3.parentNode) { return null; }
        var guestReg = h3.parentNode.querySelector('[' + GUEST_REG_ATTR + ']');
        return guestReg || h3;
    }

    function ensureMessage(h3, text) {
        if (!h3 || !h3.parentNode) { return false; }

        var existing = h3.parentNode.querySelector('[' + MSG_ATTR + ']');
        if (existing) {
            if (existing.textContent !== text) {
                existing.textContent = text;
            }
            // Keep stacked under guest-reg when that blurb appears later.
            var anchor = insertAnchor(h3);
            if (anchor && existing.previousSibling !== anchor) {
                if (anchor.nextSibling) {
                    h3.parentNode.insertBefore(existing, anchor.nextSibling);
                } else {
                    h3.parentNode.appendChild(existing);
                }
            }
            return true;
        }

        var span = document.createElement('span');
        span.setAttribute(MSG_ATTR, '1');
        span.setAttribute('style', MSG_STYLE);
        span.textContent = text;

        var anchor = insertAnchor(h3);
        if (anchor.nextSibling) {
            h3.parentNode.insertBefore(span, anchor.nextSibling);
        } else {
            h3.parentNode.appendChild(span);
        }
        return true;
    }

    function tryInject(reservationId) {
        if (!reservationId) { return false; }
        if (String(CB.context().reservationId) !== String(reservationId)) { return false; }
        var message = cache[reservationId];
        if (!message) { return false; }
        var h3 = document.querySelector('.page-title h3');
        if (!h3) { return false; }
        return ensureMessage(h3, message);
    }

    function scheduleInject(reservationId) {
        if (!reservationId) { return; }
        if (String(CB.context().reservationId) !== String(reservationId)) { return; }

        if (tryInject(reservationId)) {
            if (String(keepAliveReservationId) !== String(reservationId)) {
                startKeepAlive(reservationId);
            }
            return;
        }

        if (pendingTitleWaitId === reservationId) { return; }
        pendingTitleWaitId = reservationId;
        CB.waitFor('.page-title h3', { timeout: 30000, settle: 200 }).then(function (h3) {
            if (pendingTitleWaitId === reservationId) {
                pendingTitleWaitId = null;
            }
            if (!h3) { return; }
            if (String(CB.context().reservationId) !== String(reservationId)) { return; }
            if (tryInject(reservationId)) {
                startKeepAlive(reservationId);
            }
        });
    }

    function waitForCache(reservationId, timeoutMs) {
        return new Promise(function (resolve) {
            if (cache[reservationId]) {
                resolve(cache[reservationId]);
                return;
            }

            var done = false;
            var timer = null;

            function cleanup() {
                if (done) { return; }
                done = true;
                window.removeEventListener(DATA_EVENT, onData);
                if (timer) { clearTimeout(timer); }
            }

            function onData(event) {
                if (!event.detail || String(event.detail.reservationId) !== String(reservationId)) {
                    return;
                }
                cleanup();
                resolve(cache[reservationId] || null);
            }

            window.addEventListener(DATA_EVENT, onData);
            timer = setTimeout(function () {
                cleanup();
                resolve(cache[reservationId] || null);
            }, timeoutMs == null ? 60000 : timeoutMs);
        });
    }

    function stopKeepAliveObserver() {
        if (keepAliveObserver) {
            keepAliveObserver.disconnect();
            keepAliveObserver = null;
        }
        keepAliveReservationId = null;
    }

    function stopKeepAlive() {
        stopKeepAliveObserver();
        clearMessage();
    }

    // Vue may rewrite .page-title; re-inject after those mutations.
    function startKeepAlive(reservationId) {
        stopKeepAliveObserver();
        keepAliveReservationId = reservationId;

        var pending = false;
        keepAliveObserver = new MutationObserver(function () {
            if (pending) { return; }
            if (String(CB.context().reservationId) !== String(keepAliveReservationId)) {
                stopKeepAlive();
                return;
            }
            pending = true;
            setTimeout(function () {
                pending = false;
                if (String(CB.context().reservationId) !== String(keepAliveReservationId)) {
                    stopKeepAlive();
                    return;
                }
                tryInject(keepAliveReservationId);
            }, 100);
        });
        keepAliveObserver.observe(document.body || document.documentElement, {
            childList: true,
            subtree: true
        });
    }

    installXhrHook();

    CB.onReservation('prepaid-extras', function (ctx, meta) {
        stopKeepAlive();
        pendingTitleWaitId = null;

        var reservationId = String(ctx.reservationId);
        var propertyId = ctx.propertyId;

        // Kick off folio fetch immediately; do not wait for the title.
        var fetchPromise = fetchTransactions(reservationId, propertyId);

        return CB.waitFor('.page-title h3', {
            skipExisting: !!(meta && meta.skipExisting),
            settle: 500
        }).then(function (h3) {
            if (!h3) { return false; }
            if (String(CB.context().reservationId) !== reservationId) { return false; }

            return fetchPromise.then(function (message) {
                if (!message) { return true; } // no extras is a successful idle state
                if (String(CB.context().reservationId) !== reservationId) { return false; }

                var title = document.querySelector('.page-title h3');
                if (!title) { return false; }
                ensureMessage(title, message);
                startKeepAlive(reservationId);
                return true;
            });
        });
    });
})();
