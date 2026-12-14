package au.org.ala.collectory

import grails.async.Promises
import grails.testing.web.controllers.ControllerUnitTest
import spock.lang.Specification

class GbifControllerSpec extends Specification implements ControllerUnitTest<GbifController> {

    def asyncService = Mock(AsyncServiceContract)

    interface AsyncServiceContract {
        def updateAllResources()
    }

    def setup() {
        config.gbifRegistrationRole = 'ROLE_ADMIN'
        config.ROLE_ADMIN = 'ROLE_ADMIN'
        def auth = new CollectoryAuthService()
        auth.grailsApplication = grailsApplication
        controller.collectoryAuthService = auth
        controller.asyncGbifRegistryService = asyncService
    }

    def "syncAllResources starts the GBIF sync for a user with the GBIF registration role"() {
        given:
        request.addUserRole('ROLE_ADMIN')

        when:
        def model = controller.syncAllResources()

        then:
        1 * asyncService.updateAllResources() >> Promises.createBoundPromise([:])
        model.errorMessage == ''
    }

    def "syncAllResources reports insufficient privileges for other users"() {
        given:
        request.addUserRole('ROLE_EDITOR')

        when:
        def model = controller.syncAllResources()

        then:
        0 * asyncService.updateAllResources()
        model.errorMessage
    }

    def "startAutomaticSync answers 400 and starts nothing when no uids are given"() {
        given:
        controller.gbifSyncService = Mock(GbifSyncService)
        request.method = 'POST'
        request.contentType = 'application/json'
        request.content = '{"scope":"uids","uids":[]}'.bytes

        when:
        controller.startAutomaticSync()

        then:
        response.status == 400
        0 * controller.gbifSyncService.startSyncIfIdle(_, _)
    }

    def "startAutomaticSync answers 400 for an unknown scope"() {
        given:
        controller.gbifSyncService = Mock(GbifSyncService)
        request.method = 'POST'
        request.contentType = 'application/json'
        request.content = '{"scope":"everything"}'.bytes

        when:
        controller.startAutomaticSync()

        then:
        response.status == 400
        0 * controller.gbifSyncService.startSyncIfIdle(_, _)
    }

    def "startAutomaticSync refuses unknown uids and names them"() {
        given:
        DataResource.metaClass.static.findAllByUidInList = { List uids -> [new DataResource(uid: 'dr-known', name: 'Known', guid: 'g', gbifDataset: true)] }
        controller.gbifSyncService = Mock(GbifSyncService)
        request.method = 'POST'
        request.contentType = 'application/json'
        request.content = '{"scope":"uids","uids":["dr-known","dr-missing"]}'.bytes

        when:
        controller.startAutomaticSync()

        then:
        response.status == 400
        response.text.contains('dr-missing')
        0 * controller.gbifSyncService.startSyncIfIdle(_, _)

        cleanup:
        GroovySystem.metaClassRegistry.removeMetaClass(DataResource)
    }

    def "option 2 without a selected resource goes back to the scan page with a message"() {
        given:
        controller.params.method = 'orphans'

        when:
        controller.launchScan()

        then:
        response.redirectedUrl.contains('syncScan')
        flash.message.contains('Select at least one')
    }
}
