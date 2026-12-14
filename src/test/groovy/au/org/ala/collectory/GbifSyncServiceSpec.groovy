package au.org.ala.collectory

import grails.testing.services.ServiceUnitTest
import spock.lang.Specification

class GbifSyncServiceSpec extends Specification implements ServiceUnitTest<GbifSyncService> {

    def gbifService = Mock(GbifService)

    def setup() {
        service.gbifService = gbifService
    }

    private DataResource resource(Map props) {
        def dr = new DataResource(uid: 'dr-test', name: 'Test', guid: 'some-guid', gbifDataset: true,
                lastUpdated: new Date(0), connectionParameters: '{}')
        props.each { k, v -> dr[k] = v }
        dr
    }

    private Map download(Map predicate) {
        [request: [predicate: predicate]]
    }

    def "a resource with no area recorded is updated without an area filter"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date()

        when:
        def plan = service.planResource(resource([:]))

        then:
        plan.action == 'UPDATE'
        plan.scope == [type: 'none']
    }

    def "a resource with a country is updated with that country code"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date()

        when:
        def plan = service.planResource(resource(repatriationCountry: 'BE'))

        then:
        plan.action == 'UPDATE'
        plan.country == 'BE'
        plan.reason.contains('country BE')
    }

    def "a resource with a region is updated with that region code, even when a country is also recorded"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date()

        when:
        def plan = service.planResource(resource(repatriationCountry: 'BE', connectionParameters: '{"region":"BEL.2_1"}'))

        then:
        plan.action == 'UPDATE'
        plan.region == 'BEL.2_1'
        plan.scope == [type: 'gadm', value: 'BEL.2_1']
    }

    def "a resource without a GBIF key is refused"() {
        when:
        def plan = service.planResource(resource(guid: null))

        then:
        plan.action == 'REFUSE'
    }

    def "a resource already up to date with GBIF is skipped"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date(0)

        when:
        def plan = service.planResource(resource(lastUpdated: new Date(10000)))

        then:
        plan.action == 'SKIP'
    }

    def "a region download matches only the same GADM region"() {
        expect:
        service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'GADM_GID', value: 'BEL.2_1']]]), [type: 'gadm', value: 'BEL.2_1'])
        !service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'GADM_GID', value: 'BEL.1_1']]]), [type: 'gadm', value: 'BEL.2_1'])
    }

    def "a country download matches only the same country"() {
        expect:
        service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'COUNTRY', value: 'BE']]]), [type: 'country', value: 'BE'])
        !service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'COUNTRY', value: 'NL']]]), [type: 'country', value: 'BE'])
    }

    def "a download with a polygon matches only the stored polygon"() {
        expect:
        service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'within', geometry: 'POLYGON((0 0,1 0,1 1,0 0))']]]), [type: 'polygon', value: 'POLYGON((0 0,1 0,1 1,0 0))'])
        !service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'COUNTRY', value: 'BE']]]), [type: 'polygon', value: 'POLYGON((0 0,1 0,1 1,0 0))'])
    }

    def "a download without an area filter matches only when GBIF applied no area predicate"() {
        expect:
        service.filterMatches(download([type: 'equals', key: 'DATASET_KEY', value: 'x']), [type: 'none'])
        !service.filterMatches(download([type: 'and', predicates: [
                [type: 'equals', key: 'DATASET_KEY', value: 'x'],
                [type: 'equals', key: 'COUNTRY', value: 'BE']]]), [type: 'none'])
    }

    def "a stored scope takes precedence over the region and country"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date()

        when:
        def plan = service.planResource(resource(repatriationCountry: 'BE',
                connectionParameters: '{"region":"BEL.2_1","scope":{"type":"country","value":"BE"}}'))

        then:
        plan.scope == [type: 'country', value: 'BE']
    }

    def "a resource without a stored scope uses its region, then its country, then no filter"() {
        expect:
        service.scopeOf(resource(connectionParameters: '{"region":"BEL.2_1"}')) == [type: 'gadm', value: 'BEL.2_1']
        service.scopeOf(resource(repatriationCountry: 'BE')) == [type: 'country', value: 'BE']
        service.scopeOf(resource([:])) == [type: 'none']
    }

    def "updates use the stored scope exactly"() {
        when:
        service.startScopedDownload('some-guid', [type: 'polygon', value: 'POLY'])
        service.startScopedDownload('some-guid', [type: 'gadm', value: 'BEL.2_1'])
        service.startScopedDownload('some-guid', [type: 'country', value: 'BE'])
        service.startScopedDownload('some-guid', [type: 'none'])

        then:
        1 * gbifService.startGBIFDownloadWithinGeometry('some-guid', 'POLY')
        1 * gbifService.startGBIFDownloadForRegion('some-guid', 'BEL.2_1')
        1 * gbifService.startGBIFDownload('some-guid', 'BE')
        1 * gbifService.startGBIFDownload('some-guid', null)
    }

    def "a resource that is not a GBIF dataset is refused"() {
        when:
        def plan = service.planResource(resource(gbifDataset: false))

        then:
        plan.action == 'REFUSE'
        0 * gbifService.getGbifDatasetLastUpdated(_)
    }

    def "a resource is updated when GBIF published after the stored GBIF date, even if it was edited later"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date(20000)

        when:
        def plan = service.planResource(resource(lastUpdated: new Date(30000),
                connectionParameters: '{"gbifPubDate":10000}'))

        then:
        plan.action == 'UPDATE'
    }

    def "a resource is skipped when GBIF has not published since the stored GBIF date"() {
        given:
        gbifService.getGbifDatasetLastUpdated('some-guid') >> new Date(10000)

        when:
        def plan = service.planResource(resource(lastUpdated: new Date(30000),
                connectionParameters: '{"gbifPubDate":10000}'))

        then:
        plan.action == 'SKIP'
    }

    def "an archive with no records is refused"() {
        when:
        GbifSyncService.checkArchive(0, 0, null)

        then:
        thrown(IllegalStateException)
    }

    def "an archive whose count differs from GBIF is refused"() {
        when:
        GbifSyncService.checkArchive(99, 100, null)

        then:
        thrown(IllegalStateException)
    }

    def "an archive that lost more than half of its stored records is refused"() {
        when:
        GbifSyncService.checkArchive(400, 400, 1000)

        then:
        thrown(IllegalStateException)
    }

    def "an archive that matches GBIF and keeps most of its records is accepted"() {
        when:
        GbifSyncService.checkArchive(900, 900, 1000)

        then:
        noExceptionThrown()
    }

    def "a new sync is not started while another run is active"() {
        given:
        service.runs['running-run'] = [loadGuid: 'running-run', status: 'RUNNING']

        expect:
        service.startSyncIfIdle(['dr-test'], 'label') == null
    }

    def "the baseline count is read from the archive the resource uses"() {
        given:
        File archive = File.createTempFile('dwca-baseline', '.zip')
        archive.deleteOnExit()
        new java.util.zip.ZipOutputStream(new FileOutputStream(archive)).withCloseable { zip ->
            zip.putNextEntry(new java.util.zip.ZipEntry('occurrence.txt'))
            zip.write("gbifID\tcountry\n1\tBE\n2\tBE\n3\tBE\n".bytes)
            zip.closeEntry()
        }
        def dr = resource(connectionParameters: groovy.json.JsonOutput.toJson([url: "file:///${archive.absolutePath}"]))

        expect:
        service.archiveRecordCount(dr) == 3
    }

    def "a resource whose archive cannot be found is refused before any download is requested"() {
        given:
        def dr = resource(connectionParameters: '{"url":"file:////no/such/archive.zip"}')

        when:
        service.archiveRecordCount(dr)

        then:
        thrown(IllegalStateException)
        0 * gbifService.startGBIFDownload(_, _)
    }

    def "the archive path is taken from the file: URL"() {
        expect:
        GbifSyncService.archiveFileOf(resource(connectionParameters: '{"url":"file:////data/collectory/upload/x.zip"}')) ==
                new File('/data/collectory/upload/x.zip')
    }

    def "saving the connection form keeps the GBIF area filter and sync details it does not send"() {
        when:
        Map kept = GbifSyncService.preserveSyncParameters([protocol: 'DwCA', url: 'file:///new.zip'],
                '{"url":"file:///old.zip","scope":{"type":"gadm","value":"BEL.2_1"},"region":"BEL.2_1","gbifPubDate":1000,"recordCount":42}')

        then:
        kept.url == 'file:///new.zip'
        kept.scope == [type: 'gadm', value: 'BEL.2_1']
        kept.region == 'BEL.2_1'
        kept.gbifPubDate == 1000
        kept.recordCount == 42
    }

    def "a value sent by the form is not overwritten by the stored one"() {
        expect:
        GbifSyncService.preserveSyncParameters([scope: [type: 'none']], '{"scope":{"type":"gadm","value":"BEL.2_1"}}').scope == [type: 'none']
    }

    def "unknown uids are reported"() {
        expect:
        GbifSyncService.unknownUids(['dr1', 'drX', 'dr2'], ['dr1', 'dr2']) == ['drX']
        GbifSyncService.unknownUids(['dr1'], ['dr1']) == []
    }

    def "the active run is the one still running"() {
        given:
        service.runs['old'] = [loadGuid: 'old', status: 'COMPLETED', startedAt: new Date(1000)]
        service.runs['now'] = [loadGuid: 'now', status: 'RUNNING', startedAt: new Date(2000)]

        expect:
        service.activeRun().loadGuid == 'now'
    }

    def "the history lists the newest run first"() {
        given:
        service.runs['a'] = [loadGuid: 'a', status: 'COMPLETED', startedAt: new Date(1000)]
        service.runs['b'] = [loadGuid: 'b', status: 'COMPLETED', startedAt: new Date(3000)]
        service.runs['c'] = [loadGuid: 'c', status: 'COMPLETED', startedAt: new Date(2000)]

        expect:
        service.recentRuns()*.loadGuid == ['b', 'c', 'a']
    }

    def "the history keeps the running run and drops the oldest finished runs"() {
        given:
        (1..(GbifSyncService.MAX_HISTORY + 5)).each { int i ->
            String guid = 'old-' + i
            service.runs[guid] = [loadGuid: guid, status: 'COMPLETED', startedAt: new Date(i)]
        }
        service.runs['running'] = [loadGuid: 'running', status: 'RUNNING', startedAt: new Date(0)]

        when:
        service.pruneHistory()

        then:
        service.runs.size() == GbifSyncService.MAX_HISTORY
        service.runs.containsKey('running')
        !service.runs.containsKey('old-1')
        service.runs.containsKey('old-' + (GbifSyncService.MAX_HISTORY + 5))
    }
}
