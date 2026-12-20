package au.org.ala.collectory

import grails.testing.gorm.DataTest
import grails.testing.services.ServiceUnitTest
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Specification

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Reading the archive of a GBIF download ("Upload GBIF file").
 */
class GbifServiceSpec extends Specification implements ServiceUnitTest<GbifService>, DataTest {

    File dir

    def setup() {
        dir = File.createTempDir()
    }

    def cleanup() {
        dir?.deleteDir()
    }

    private File archive(Map<String, String> entries) {
        File zip = new File(dir, 'download.zip')
        new ZipOutputStream(new FileOutputStream(zip)).withCloseable { out ->
            entries.each { name, text ->
                out.putNextEntry(new ZipEntry(name))
                out.write(text.getBytes('UTF-8'))
                out.closeEntry()
            }
        }
        zip
    }

    def "#293 the details of a GBIF download are read from its EML"() {
        given:
        def eml = '''<?xml version="1.0" encoding="UTF-8"?>
<eml:eml xmlns:eml="eml://ecoinformatics.org/eml-2.1.1" packageId="4a3d9c2e-1111-2222-3333-444455556666">
  <dataset>
    <title>Global Roadkill Data – Ñandú</title>
    <abstract><para>A description</para></abstract>
    <contact><phone>+61 2 0000 0000</phone><electronicMailAddress>a@example.org</electronicMailAddress></contact>
  </dataset>
  <additionalMetadata><metadata><gbif>
    <citation>Smith et al. 2024</citation>
    <rights>Dataset: Global Roadkill Data</rights>
  </gbif></metadata></additionalMetadata>
</eml:eml>'''

        when:
        def json = service.extractDataResourceJSON(archive(['dataset/4a3d9c2e.xml': eml]), dir)

        then:
        json.guid == '4a3d9c2e-1111-2222-3333-444455556666'
        json.name == 'Global Roadkill Data – Ñandú'
        json.email == 'a@example.org'
        json.citation == 'Smith et al. 2024'
        json.rights == 'Dataset: Global Roadkill Data'
    }

    def "dataset worker completes and releases loading after archive #outcome"() {
        given:
        def tasks = []
        service.pool.shutdown()
        service.pool = [submit: { task ->
            def future = task instanceof Callable ? new FutureTask(task as Callable) : new FutureTask(task as Runnable, null)
            tasks << future
            future.run()
            future
        }]
        service.dataResourceFetchService = [findByGuidSafe: { String guid -> null }]
        service.grailsApplication = [config: [uploadFilePath: dir.absolutePath, gbifApiUrl: dir.toURI().toString()]]
        File download = new File(dir, 'occurrence/download/request/id.zip')
        download.parentFile.mkdirs()
        download.text = 'archive'
        service.metaClass.isDataAvailableForResource = { String guid -> true }
        service.metaClass.startGBIFDownload = { String guid, String country -> 'id' }
        service.metaClass.getDownloadStatus = { String id -> 'SUCCEEDED' }
        service.metaClass.createOrUpdateGBIFResource = { File file ->
            if (fail) throw new IOException('archive move failed')
            [uid: 'dr1']
        }
        service.metaClass.storeDownloadScope = { String uid, Map scope -> }
        def storedParams = [:]
        service.metaClass.getGbifDatasetLastUpdated = { String guid -> new Date(1234L) }
        service.metaClass.mergeConnectionParameters = { String uid, Map values -> storedParams.putAll(values) }

        when:
        def load = service.downloadGbifDataset('dataset', null, null)

        then:
        load.isComplete()
        !service.loading
        load.phase == expectedPhase
        load.dataResourceUid == (fail ? null : 'dr1')
        fail || storedParams.gbifPubDate == 1234L
        if (fail) {
            try {
                tasks[1].get()
                assert false: 'Expected the worker to propagate the failure'
            } catch (ExecutionException e) {
                assert e.cause instanceof IOException
                assert e.cause.message == 'archive move failed'
            }
        }

        when:
        service.metaClass.isDataAvailableForResource = { String guid -> false }
        def nextLoad = service.downloadGbifDataset('next-dataset', null, null)

        then:
        nextLoad.isComplete()
        service.getDatasetKeyStatusInfoFor('next-dataset').is(nextLoad)
        !service.loading

        where:
        outcome   | fail  | expectedPhase
        'failure' | true  | 'GBIF download or data resource creation failed.'
        'success' | false | 'Data Resource Created'
    }

    def "dataset worker completes when GBIF download cannot be started"() {
        given:
        service.pool.shutdown()
        service.pool = [submit: { task ->
            def future = task instanceof Callable ? new FutureTask(task as Callable) : new FutureTask(task as Runnable, null)
            future.run()
            future
        }]
        service.dataResourceFetchService = [findByGuidSafe: { String guid -> null }]
        service.metaClass.isDataAvailableForResource = { String guid -> true }
        service.metaClass.startGBIFDownload = { String guid, String country -> null }

        when:
        def load = service.downloadGbifDataset('dataset', null, null)

        then:
        load.isComplete()
        !service.loading
        load.phase == 'Failed. Please check your authentication credentials are valid.'
    }

    def "applying a synced archive to a resource with unique key #configured stores #stored"() {
        given:
        mockDomain(DataResource)
        grailsApplication.config.uploadFilePath = dir.path
        grailsApplication.config.gbifUniqueKeyTerm = 'occurrenceID'
        def dr = new DataResource(uid: 'dr1', name: 'Test', userLastModified: 'test',
                connectionParameters: JsonOutput.toJson(configured == null ? [:] : [termsForUniqueKey: configured]))
        dr.save(flush: true, failOnError: true)
        service.dataResourceFetchService = Stub(DataResourceFetchService) { findByUidSafe('dr1') >> dr }

        when:
        service.applyDwCA(archive(['occurrence.txt': 'gbifID']), 'dr1')
        def connection = new JsonSlurper().parseText(dr.connectionParameters)

        then:
        connection.termsForUniqueKey == stored
        connection.url.endsWith('download.zip')

        cleanup:
        grailsApplication.config.gbifUniqueKeyTerm = ''

        where:
        configured                                || stored
        ['http://rs.gbif.org/terms/1.0/gbifID']   || ['http://rs.gbif.org/terms/1.0/gbifID']
        ['institutionCode', 'catalogNumber']      || ['institutionCode', 'catalogNumber']
        null                                      || ['occurrenceID']
        []                                        || ['occurrenceID']
        ['']                                      || ['occurrenceID']
    }

    def "the default unique key is the full gbifID URI"() {
        expect:
        GbifService.uniqueKeyTerms(null, '') == ['http://rs.gbif.org/terms/1.0/gbifID']
    }
}
