package au.org.ala.collectory

import au.org.ala.collectory.resources.gbif.GbifDataSourceAdapter
import grails.testing.gorm.DataTest
import groovy.json.JsonSlurper
import spock.lang.Specification

/**
 * The connection that an external GBIF load stores with the resource.
 */
class GbifDataSourceAdapterSpec extends Specification implements DataTest {

    private Map connectionFor(ExternalResourceBean resource, Map existing) {
        def adapter = new GbifDataSourceAdapter(new DataSourceConfiguration(country: 'BE'))
        Map update = adapter.buildConnection(new File('/tmp/archive.zip'), adapter.configuration, existing, resource) as Map
        new JsonSlurper().parseText(update.connectionParameters as String) as Map
    }

    def "the GBIF publication date from the dataset listing is stored for the automatic sync"() {
        given:
        Date published = new Date(1700000000000L)

        when:
        Map connection = connectionFor(new ExternalResourceBean(guid: 'g', sourceUpdated: published), [gbifPubDate: 1L])

        then:
        connection.gbifPubDate == published.time
    }

    def "the stored publication date is kept when GBIF gave none"() {
        when:
        Map connection = connectionFor(new ExternalResourceBean(guid: 'g'), [gbifPubDate: 1L])

        then:
        connection.gbifPubDate == 1L
    }

    def "the unique key configured on the resource is kept"() {
        when:
        Map connection = connectionFor(new ExternalResourceBean(guid: 'g'), [termsForUniqueKey: ['catalogNumber']])

        then:
        connection.termsForUniqueKey == ['catalogNumber']
    }

    def "a resource without a unique key gets the default"() {
        expect:
        connectionFor(new ExternalResourceBean(guid: 'g'), [:]).termsForUniqueKey == ['http://rs.gbif.org/terms/1.0/gbifID']
    }
}
