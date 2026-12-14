package au.org.ala.collectory

import org.apache.commons.io.FileUtils
import org.apache.commons.io.IOUtils
import org.apache.http.HttpHeaders
import org.apache.http.client.methods.HttpGet
import org.apache.http.impl.client.HttpClientBuilder

import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * Automatic GBIF synchronisation.
 *
 * Only the resources that are linked to a GBIF dataset and that GBIF has published after the last download
 * are reloaded. Each one is reloaded with the area (region, country or polygon) it was originally loaded with,
 * so Flanders stays Flanders. A new archive is only put in place after it has passed the checks in checkArchive.
 *
 * Every step is logged with the prefix [GBIF-SYNC].
 */
class GbifSyncService {

    def grailsApplication
    def gbifService

    static final int MAX_ATTEMPTS = 3
    static final long RETRY_WAIT_MS = 30000L
    static final long POLL_WAIT_MS = 60000L
    static final int MAX_POLLS = 720
    static final List END_STATUSES = ["SUCCEEDED", "CANCELLED", "FAILED", "KILLED", "SUSPENDED", "UNKNOWN"]
    static final double MIN_RECORD_RATIO = 0.5
    static final int MAX_HISTORY = 30

    def executor = Executors.newSingleThreadExecutor()
    def runs = new ConcurrentHashMap()

    /**
     * Starts a synchronisation run for the resources with the given uids.
     * Nothing is planned or downloaded in the request: both happen in the background, one run after the other.
     */
    Map startSync(List<String> uids, String label) {
        String loadGuid = UUID.randomUUID().toString()
        runs[loadGuid] = [loadGuid: loadGuid, label: label, startedAt: new Date(), status: 'RUNNING', plan: [], results: new ConcurrentHashMap()]
        executor.submit({ runSync(loadGuid, uids) } as Callable)
        pruneHistory()
        log.info("[GBIF-SYNC] run ${loadGuid} queued for ${label}")
        [loadGuid: loadGuid, status: 'RUNNING']
    }

    /**
     * True while a run is queued or running. A new automatic run is refused in that case.
     * True while a run is queued or running. A new run is refused in that case.
     */
    boolean isRunning() {
        runs.values().any { it.status == 'RUNNING' }
    }

    /**
     * Starts a synchronisation run for the resources with the given uids, but only when no other run is queued
     * or running. Returns null when a run is already active.
     * The check and the start are one synchronised step, so two requests at the same time cannot both start a run.
     * Nothing is planned or downloaded in the request: both happen in the background.
     */
    synchronized Map startSyncIfIdle(List<String> uids, String label) {
        if (isRunning()) {
            return null
        }
        String loadGuid = UUID.randomUUID().toString()
        runs[loadGuid] = [loadGuid: loadGuid, label: label, startedAt: new Date(), status: 'RUNNING', plan: [], results: new ConcurrentHashMap()]
        executor.submit({ runSync(loadGuid, uids) } as Callable)
        log.info("[GBIF-SYNC] run ${loadGuid} queued for ${label}")
        [loadGuid: loadGuid, status: 'RUNNING']
    }

    /**
     * The number of records in the archive the resource uses now.
     * Throws when that archive cannot be read, so that the update is not made unchecked.
     */
    int archiveRecordCount(DataResource dr) {
        File archive = archiveFileOf(dr)
        if (!archive?.exists()) {
            throw new IllegalStateException("The current archive of ${dr.uid} cannot be found, so the update cannot be checked; nothing was changed")
        }
        countRecords(archive)
    }

    /**
     * The connection parameters that a connection-form save does not manage, and that a sync needs:
     * the GBIF area filter and the sync details. They are kept when a form saves the connection.
     */
    static final List PRESERVED_PARAMETERS = ['scope', 'region', 'gbifPubDate', 'recordCount']

    /**
     * Keeps the preserved values that the form did not send, so that saving the connection form cannot widen a
     * filtered GBIF resource at the next sync.
     */
    static Map preserveSyncParameters(Map updated, String existingJson) {
        Map existing = new groovy.json.JsonSlurper().parseText(existingJson ?: '{}') as Map
        PRESERVED_PARAMETERS.each { key ->
            if (!updated.containsKey(key) && existing.containsKey(key)) {
                updated[key] = existing[key]
            }
        }
        updated
    }

    /**
     * The uids that were asked for but do not exist as data resources.
     */
    static List<String> unknownUids(List<String> requested, List<String> found) {
        requested.findAll { !(it in found) }
    }

    static File archiveFileOf(DataResource dr) {
        String url = connectionValue(dr, 'url') as String
        if (!url) {
            return null
        }
        new File(url.replaceFirst('^file:/+', '/'))
    }

    Map status(String loadGuid) {
        runs[loadGuid]
    }

    /**
     * The run that is queued or running now, or null.
     */
    Map activeRun() {
        runs.values().find { it.status == 'RUNNING' }
    }

    /**
     * The most recent runs, newest first, for the history on the scan page.
     */
    List recentRuns(int max = 20) {
        runs.values().sort { it.startedAt }.reverse().take(max)
    }

    /**
     * Keeps the history short: the oldest finished runs are forgotten once there are more than MAX_HISTORY.
     */
    synchronized void pruneHistory() {
        int excess = runs.size() - MAX_HISTORY
        if (excess <= 0) {
            return
        }
        List finished = new ArrayList(runs.values()).findAll { it.status != 'RUNNING' }
        finished.sort { it.startedAt }
        finished.take(excess).each { runs.remove(it.loadGuid) }
    }

    void runSync(String loadGuid, List<String> uids) {
        try {
            List<DataResource> found = DataResource.withTransaction { DataResource.findAllByUidInList(uids) }
            List plan = uids.collect { uid ->
                DataResource dr = found.find { it.uid == uid }
                dr ? safePlan(dr) : [uid: uid, name: null, action: 'REFUSE', reason: 'No data resource with this uid']
            }
            runs[loadGuid].plan = plan
            plan.findAll { it.action != 'UPDATE' }.each { record(loadGuid, it.uid, it.action, it.reason) }
            plan.findAll { it.action == 'UPDATE' }.each { Map item ->
                record(loadGuid, item.uid, 'RUNNING', "Requesting GBIF download for ${scopeLabel(item.scope)}")
                try {
                    record(loadGuid, item.uid, 'UPDATED', reloadResource(item))
                } catch (Exception e) {
                    log.error("[GBIF-SYNC] ${item.uid} failed: ${e.message}", e)
                    record(loadGuid, item.uid, 'FAILED', e.message)
                }
            }
        } catch (Exception e) {
            log.error("[GBIF-SYNC] run ${loadGuid} stopped: ${e.message}", e)
            runs[loadGuid].error = e.message
        } finally {
            runs[loadGuid].status = 'COMPLETED'
            log.info("[GBIF-SYNC] run ${loadGuid} completed")
        }
    }

    private Map safePlan(DataResource dr) {
        try {
            planResource(dr)
        } catch (Exception e) {
            log.error("[GBIF-SYNC] could not plan ${dr.uid}: ${e.message}", e)
            [uid: dr.uid, name: dr.name, action: 'REFUSE', reason: "Could not check GBIF: ${e.message}"]
        }
    }

    void record(String loadGuid, String uid, String status, String message) {
        runs[loadGuid].results[uid] = [status: status, message: message, time: new Date()]
        log.info("[GBIF-SYNC] ${uid}: ${status} ${message ?: ''}")
    }

    /**
     * Decides what happens to one resource. Nothing is downloaded here.
     */
    Map planResource(DataResource dr) {
        Map plan = [uid: dr.uid, name: dr.name, guid: dr.guid, lastUpdated: dr.lastUpdated,
                    region: dr.region, country: dr.repatriationCountry, scope: scopeOf(dr), action: 'REFUSE', reason: '']
        if (!dr.gbifDataset) {
            plan.reason = 'Not a GBIF dataset, so there is no GBIF download to update it from'
            return plan
        }
        if (!dr.guid) {
            plan.reason = 'No GBIF key on this resource'
            return plan
        }
        Date pubDate = gbifService.getGbifDatasetLastUpdated(dr.guid)
        plan.pubDate = pubDate
        if (!pubDate) {
            plan.reason = 'GBIF publication date unavailable'
            return plan
        }
        Date lastSynced = lastSyncedAt(dr)
        if (lastSynced && !pubDate.after(lastSynced)) {
            plan.action = 'SKIP'
            plan.reason = "Already up to date with GBIF (downloaded for GBIF publication ${lastSynced})"
            return plan
        }
        plan.action = 'UPDATE'
        plan.reason = "GBIF published ${pubDate} after the last download ${lastSynced}, area ${scopeLabel(plan.scope)}"
        plan
    }

    /**
     * The GBIF publication date of the archive that is in place now.
     * Resources synced before this was stored fall back to the collectory's last update, as before.
     */
    Date lastSyncedAt(DataResource dr) {
        def stored = connectionValue(dr, 'gbifPubDate')
        if (stored != null) {
            return new Date(stored as long)
        }
        dr.lastUpdated
    }

    static Object connectionValue(DataResource dr, String key) {
        def parsed = new groovy.json.JsonSlurper().parseText(dr.connectionParameters ?: '{}')
        parsed instanceof Map ? parsed[key] : null
    }

    /**
     * The area filter of the original download: the scope stored with the resource, else the region,
     * else the country (resources downloaded before scopes were stored), else no area filter.
     */
    Map scopeOf(DataResource dr) {
        def stored = connectionValue(dr, 'scope')
        if (stored instanceof Map && stored.type) {
            return stored as Map
        }
        if (dr.region) return [type: 'gadm', value: dr.region]
        if (dr.repatriationCountry) return [type: 'country', value: dr.repatriationCountry]
        [type: 'none']
    }

    String scopeLabel(Map scope) {
        switch (scope.type) {
            case 'none': return 'none (no area filter)'
            case 'polygon': return 'polygon filter (WKT)'
            default: return "${scope.type} ${scope.value}"
        }
    }

    String startScopedDownload(String guid, Map scope) {
        switch (scope.type) {
            case 'gadm': return gbifService.startGBIFDownloadForRegion(guid, scope.value as String)
            case 'country': return gbifService.startGBIFDownload(guid, scope.value as String)
            case 'polygon': return gbifService.startGBIFDownloadWithinGeometry(guid, scope.value as String)
            default: return gbifService.startGBIFDownload(guid, null)
        }
    }

    /**
     * Downloads the resource again with its original area, checks the download, and only then replaces the archive.
     */
    String reloadResource(Map item) {
        DataResource before = DataResource.withTransaction { DataResource.findByUid(item.uid) }
        String regionBefore = before.region
        // The baseline for the shrink check is the archive in place now. A stored count can be stale when an archive is replaced outside a sync.
        Integer recordsBefore = archiveRecordCount(before)

        String downloadId = startScopedDownload(item.guid, item.scope)
        if (!downloadId) {
            throw new IllegalStateException("GBIF refused the download request (see the 'refused' line above)")
        }
        String status = waitForDownload(downloadId)
        if (status != 'SUCCEEDED') {
            throw new IllegalStateException("GBIF download ${downloadId} ended with status ${status}; nothing was changed")
        }

        Map download = retry { gbifService.getJSONWSWithAuth(grailsApplication.config.gbifApiUrl + "occurrence/download/" + downloadId, grailsApplication.config.gbifApiUser, grailsApplication.config.gbifApiPassword) }
        if (!download) {
            throw new IllegalStateException("Could not read GBIF download ${downloadId}; nothing was changed")
        }
        if (!filterMatches(download, item.scope)) {
            throw new IllegalStateException("GBIF download ${downloadId} does not use the area of ${scopeLabel(item.scope)}; nothing was changed")
        }

        File dir = new File(grailsApplication.config.uploadFilePath + File.separator + "tmp" + File.separator + downloadId)
        int records
        try {
            FileUtils.forceMkdir(dir)
            File archive = new File(dir, downloadId)
            retry { fetchArchive(download.downloadLink as String, archive) }

            records = countRecords(archive)
            checkArchive(records, download.totalRecords as Integer, recordsBefore)

            gbifService.createOrUpdateGBIFResource(archive, item.uid)
        } finally {
            // The archive has been moved into the upload folder by now (or the update failed and nothing changed)
            FileUtils.deleteQuietly(dir)
        }

        DataResource after = DataResource.withTransaction { DataResource.findByUid(item.uid) }
        if (after.region != regionBefore) {
            throw new IllegalStateException("Area changed from ${regionBefore} to ${after.region} during the update: check this resource")
        }
        gbifService.mergeConnectionParameters(item.uid, [gbifPubDate: item.pubDate.time, recordCount: records])
        "Updated with ${records} records, area ${scopeLabel(item.scope)}, GBIF download ${downloadId}"
    }

    /**
     * Refuses an archive that is empty, does not match GBIF's record count, or lost more than half of its records.
     */
    static void checkArchive(int records, Integer totalRecords, Integer recordsBefore) {
        if (records == 0) {
            throw new IllegalStateException("The new archive has no records; nothing was changed")
        }
        if (totalRecords != null && records != totalRecords) {
            throw new IllegalStateException("Archive has ${records} records but GBIF reports ${totalRecords}; nothing was changed")
        }
        if (recordsBefore != null && records < recordsBefore * MIN_RECORD_RATIO) {
            throw new IllegalStateException("The new archive has ${records} records, less than half of the ${recordsBefore} stored; nothing was changed. Check this resource by hand")
        }
    }

    /**
     * True when the download request sent to GBIF uses the same area filter as the stored scope.
     */
    boolean filterMatches(Map download, Map scope) {
        List predicates = []
        collectPredicates(download.request?.predicate, predicates)
        List within = predicates.findAll { it.type == 'within' }
        List areas = predicates.findAll { it.key in ['COUNTRY', 'GADM_GID'] }
        switch (scope.type) {
            case 'polygon':
                return areas.isEmpty() && within.size() == 1 && within[0].geometry?.replaceAll(/\s/, '') == scope.value?.replaceAll(/\s/, '')
            case 'gadm':
                return within.isEmpty() && areas.size() == 1 && areas[0].key == 'GADM_GID' && areas[0].value == scope.value
            case 'country':
                return within.isEmpty() && areas.size() == 1 && areas[0].key == 'COUNTRY' && areas[0].value == scope.value
            default:
                return within.isEmpty() && areas.isEmpty()
        }
    }

    private void collectPredicates(Object node, List found) {
        if (node instanceof Map) {
            if (node.containsKey('key') || node.containsKey('geometry')) {
                found << node
            }
            node.values().each { collectPredicates(it, found) }
        } else if (node instanceof List) {
            node.each { collectPredicates(it, found) }
        }
    }

    String waitForDownload(String downloadId) {
        for (int i = 0; i < MAX_POLLS; i++) {
            String status = retry { gbifService.getDownloadStatus(downloadId) }
            if (END_STATUSES.contains(status)) {
                return status
            }
            Thread.sleep(POLL_WAIT_MS)
        }
        return 'TIMEOUT'
    }

    void fetchArchive(String downloadLink, File target) {
        HttpGet get = new HttpGet(downloadLink)
        get.setHeader(HttpHeaders.AUTHORIZATION, basicAuth())
        def response = HttpClientBuilder.create().build().execute(get)
        try {
            if (response.getStatusLine().getStatusCode() != 200) {
                throw new IOException("Archive download failed: HTTP ${response.getStatusLine().getStatusCode()}")
            }
            target.withOutputStream { os -> IOUtils.copy(response.getEntity().getContent(), os) }
        } finally {
            response.close()
        }
    }

    int countRecords(File archive) {
        ZipFile zip = new ZipFile(archive)
        try {
            int lines = 0
            new BufferedReader(new InputStreamReader(zip.getInputStream(zip.getEntry('occurrence.txt')), 'UTF-8')).withCloseable { reader ->
                while (reader.readLine() != null) {
                    lines++
                }
            }
            return lines - 1
        } finally {
            zip.close()
        }
    }

    String basicAuth() {
        String credentials = grailsApplication.config.gbifApiUser + ':' + grailsApplication.config.gbifApiPassword
        'Basic ' + Base64.getEncoder().encodeToString(credentials.getBytes('UTF-8'))
    }

    def retry(Closure work) {
        int attempt = 1
        while (true) {
            try {
                return work()
            } catch (Exception e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e
                }
                log.warn("[GBIF-SYNC] attempt ${attempt} failed (${e.message}), retrying in ${RETRY_WAIT_MS / 1000} seconds")
                Thread.sleep(RETRY_WAIT_MS)
                attempt++
            }
        }
    }
}
