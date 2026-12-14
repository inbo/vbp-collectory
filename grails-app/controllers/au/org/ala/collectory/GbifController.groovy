package au.org.ala.collectory

import au.org.ala.PermissionRequired
import au.org.ala.collectory.resources.gbif.GbifRepatDataSourceAdapter
import au.org.ala.plugins.openapi.Path
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import grails.converters.JSON
import groovy.json.JsonSlurper
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import javax.ws.rs.Produces
import static io.swagger.v3.oas.annotations.enums.ParameterIn.PATH

class GbifController {
    def gbifRegistryService
    def asyncGbifRegistryService
    def gbifService
    def collectoryAuthService
    def gbifSyncService
    def externalDataService

    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'])
    def healthCheck() {
        gbifRegistryService.generateSyncBreakdown()
    }

    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'])
    def healthCheckLinked() {

        log.info("Starting report.....")
        def url = grailsApplication.config.biocacheServicesUrl + "/occurrences/search?q=*:*&facets=data_resource_uid&pageSize=0&facet=on&flimit=-1"
        def js = new JsonSlurper()
        def biocacheSearch = js.parse(new URL(url), "UTF-8")

        def dataResourcesWithData = [:]
        def shareable = [:]
        def licenceIssues = [:]
        def notShareable = [:]
        def providedByGBIF = [:]
        def linkedToDataProvider = [:]
        def linkedToInstitution = [:]

        biocacheSearch.facetResults[0].fieldResult.each { result ->
            def uid = result.fq.replaceAll("\"","").replaceAll("data_resource_uid:","")

            def isShareable = true

            //retrieve current licence
            def dataResource = DataResource.findByUid(uid)
            if(dataResource) {

                dataResourcesWithData[dataResource] = result.count

                //get the data provider if available...
                def linked = false

                if(dataResource.consumerInstitutions){
                    //we have an institution
                    linkedToInstitution[dataResource] = result.count
                    linked = true
                }

                if(!linked) {
                    def dataProvider = dataResource.getDataProvider()
                    if(!dataProvider){
                        isShareable = false //no institution and no data provider
                    } else {
                        linkedToDataProvider[dataResource] = result.count
                        linked = true
                    }
                }

                if(linked) {

                    if (dataResource.licenseType == null || !dataResource.licenseType.startsWith("CC")) {
                        licenceIssues[dataResource] = result.count
                        isShareable = false
                    }

                    if (!dataResource.isShareableWithGBIF) {
                        notShareable[dataResource] = result.count
                        isShareable = false
                    }

                    if (dataResource.gbifDataset) {
                        providedByGBIF[dataResource] = result.count
                        isShareable = false
                    }

                    if (isShareable) {
                        shareable[dataResource] = result.count
                    }
                }
            }
        }

        [
                dataResourcesWithData:dataResourcesWithData,
                shareable:shareable,
                licenceIssues:licenceIssues,
                notShareable:notShareable,
                providedByGBIF:providedByGBIF,
                linkedToDataProvider: linkedToDataProvider,
                linkedToInstitution: linkedToInstitution,
        ]

    }

    /**
     * Download CSV report of our ability to share resources with GBIF.
     *
     * @return
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'])
    def downloadCSV() {
        response.setContentType("text/csv")
        response.setHeader("Content-disposition", "attachment;filename=gbif-healthcheck.csv")
        gbifRegistryService.writeCSVReportForGBIF(response.outputStream)
    }

    @PermissionRequired(roles = ['gbifRegistrationRole', 'ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def syncAllResources(){
        log.info("Starting all sync resources...checking user has role ${grailsApplication.config.gbifRegistrationRole}")
        def errorMessage = ""

        try {
            if (collectoryAuthService.isAuthorised([grailsApplication.config.gbifRegistrationRole] as String[])) {
                asyncGbifRegistryService.updateAllResources()
                        .onComplete {
                            log.info "Sync complete"
                        }
                        .onError { Throwable err ->
                            log.error("An error occured ${err.message}", err)
                        }
            } else {
                errorMessage = "User does not have sufficient privileges to perform this."

                log.error("Starting all sync resources..." + errorMessage)
            }
        } catch (Exception e){
            log.error(e.getMessage(), e)
        }

        [errorMessage: errorMessage]
    }

    @SecurityRequirement(name="JWT")
    @Operation(
            method = "GET",
            tags = "gbif",
            operationId = "scanGbif",
            summary = "Update the collectory with data from external resources GBIF",
            description = "Update the collectory with data from external resources i.e. GBIF",
            parameters = [
                    @Parameter(
                            name = "uid",
                            in = PATH,
                            description = "provider uid",
                            schema = @Schema(implementation = String),
                            example = "1",
                            required = true
                    ),
            ],
            responses = [
                    @ApiResponse(
                            description = "Result of the scan operation",
                            responseCode = "200",
                            content = [
                                    @Content(
                                            mediaType = "application/json",
                                            schema = @Schema(implementation = GbifScanResponse)
                                    )
                            ],
                            headers = [
                                    @Header(name = 'Access-Control-Allow-Headers', description = "CORS header", schema = @Schema(type = "string")),
                                    @Header(name = 'Access-Control-Allow-Methods', description = "CORS header", schema = @Schema(type = "string")),
                                    @Header(name = 'Access-Control-Allow-Origin', description = "CORS header", schema = @Schema(type = "string"))
                            ]
                    )
            ],
            security = [@SecurityRequirement(name = 'openIdConnect')]
    )
    @Path("/ws/gbif/scan/{uid}")
    @Produces("application/json")
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def scan(){
        if (!params.uid || !params.uid.startsWith('dp')){
            response.sendError(400, "No valid UID supplied")
            return
        }

        DataProvider dataProvider = DataProvider.findByUid(params.uid)
        if (!dataProvider){
            response.sendError(404)
            return
        }

        def sync = gbifSyncService.startSyncIfIdle(dataProvider.resources.findAll { it.gbifDataset }*.uid, "data provider ${dataProvider.name} (${dataProvider.uid})")
        if (!sync) {
            flash.message = "A GBIF sync is already running. Its progress is shown below."
            redirect(action: "syncScan")
            return
        }
        redirect(action: "syncStatus", params: [loadGuid: sync.loadGuid])
    }

    /**
     * Starts an automatic GBIF sync and answers at once with the run id (JSON). Used by the pipeline's
     * Step Functions. Body: {"scope": "uids" | "orphans" | "all" | "provider", "uids": [...], "providerUid": "dp..."}.
     * Answers 409 when a sync is already running. Poll /ws/gbif/syncStatus?loadGuid=... for progress.
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def startAutomaticSync() {
        Map body = (request.JSON ?: [:]) as Map
        String scope = body.scope ?: 'uids'
        List<DataResource> found
        String label
        switch (scope) {
            case 'uids':
                List uids = (body.uids ?: []) as List
                if (!uids) {
                    return renderJsonError(400, "Give at least one uid in uids")
                }
                found = DataResource.findAllByUidInList(uids.collect { it.toString() })
                List missing = GbifSyncService.unknownUids(uids.collect { it.toString() }, found*.uid)
                if (missing) {
                    return renderJsonError(400, "Unknown data resource uids: ${missing.join(', ')}")
                }
                label = "${uids.size()} selected resource(s)"
                break
            case 'orphans':
                found = DataResource.findAllByDataProviderIsNull().findAll { it.gbifDataset && it.guid }
                label = "GBIF resources without a data provider"
                break
            case 'all':
                found = DataResource.all.findAll { it.gbifDataset && it.guid }
                label = "all GBIF resources"
                break
            case 'provider':
                DataProvider dataProvider = body.providerUid ? DataProvider.findByUid(body.providerUid as String) : null
                if (!dataProvider) {
                    return renderJsonError(404, "No data provider with uid ${body.providerUid}")
                }
                found = dataProvider.resources.findAll { it.gbifDataset && it.guid }.toList()
                label = "data provider ${dataProvider.name} (${dataProvider.uid})"
                break
            default:
                return renderJsonError(400, "scope must be uids, orphans, all or provider")
        }
        if (!found) {
            return renderJsonError(404, "No matching GBIF resource found")
        }
        def sync = gbifSyncService.startSyncIfIdle(found*.uid, label)
        if (!sync) {
            response.status = 409
            render([error: "A GBIF sync is already running", loadGuid: gbifSyncService.activeRun()?.loadGuid] as JSON)
            return
        }
        response.status = 202
        render([loadGuid: sync.loadGuid, status: sync.status, resources: found.size(), label: label] as JSON)
    }

    private renderJsonError(int status, String message) {
        response.status = status
        render([error: message] as JSON)
    }

    /**
     * Synchronises resources that are not attached to a data provider.
     * Pass uids=dr12,dr13 for specific resources, or orphans=true for every resource with a GBIF key and no provider.
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def scanResources() {
        List resources
        String label
        if (params.uids) {
            List uids = params.uids.toString().split(',').collect { it.trim() }.findAll { it }
            resources = DataResource.findAllByUidInList(uids)
            List missing = GbifSyncService.unknownUids(uids, resources*.uid)
            if (missing) {
                response.sendError(400, "Unknown data resource uids: ${missing.join(', ')}")
                return
            }
            label = params.source == 'orphans' ?
                    "${resources.size()} selected resource(s) without a data provider" :
                    "${resources.size()} selected data resource(s)"
        } else if (params.orphans?.toString() == 'true') {
            resources = DataResource.findAllByDataProviderIsNull().findAll { it.gbifDataset && it.guid }
            label = "${resources.size()} GBIF resource(s) without a data provider"
        } else if (params.all?.toString() == 'true') {
            resources = DataResource.all.findAll { it.gbifDataset && it.guid }
            label = "all ${resources.size()} GBIF data resource(s)"
        } else {
            response.sendError(400, "Pass uids=<comma separated resource uids>, orphans=true or all=true")
            return
        }
        if (!resources) {
            response.sendError(404, "No matching resource found")
            return
        }
        def sync = gbifSyncService.startSyncIfIdle(resources*.uid, label)
        if (!sync) {
            flash.message = "A GBIF sync is already running. Its progress is shown below."
            redirect(action: "syncScan")
            return
        }
        redirect(action: "syncStatus", params: [loadGuid: sync.loadGuid])
    }

    /**
     * Page to choose which automatic update to launch: a data provider, the orphans, or selected resources.
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def syncScan() {
        def providers = DataProvider.all.sort { it.name }
        def resources = DataResource.all.findAll { it.gbifDataset && it.guid }.sort { it.name }
        def orphans = DataResource.findAllByDataProviderIsNull().findAll { it.gbifDataset && it.guid }.sort { it.name }
        render(view: 'syncScan', model: [providers: providers, resources: resources, orphans: orphans,
                allCount: resources.size(), activeRun: gbifSyncService.activeRun(), recentRuns: gbifSyncService.recentRuns()])
    }

    /**
     * Forwards the choice made on the syncScan page to the matching scan address. The scan itself checks the login.
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def launchScan() {
        switch (params.method) {
            case 'provider':
                if (!params.providerUid) {
                    flash.message = "Choose a data provider first."
                    redirect(action: 'syncScan')
                    return
                }
                redirect(uri: "/ws/gbif/scan/${params.providerUid}")
                break
            case 'orphans':
                List uids = params.list('orphanUids').findAll { it }
                if (!uids) {
                    flash.message = "Select at least one resource without a data provider first."
                    redirect(action: 'syncScan')
                    return
                }
                redirect(uri: "/ws/gbif/scanResources?uids=" + uids.join(',') + "&source=orphans")
                break
            case 'all':
                redirect(uri: "/ws/gbif/scanResources?all=true")
                break
            case 'resources':
                List uids = params.list('resourceUids').findAll { it }
                if (!uids) {
                    flash.message = "Select at least one data resource first."
                    redirect(action: 'syncScan')
                    return
                }
                redirect(uri: "/ws/gbif/scanResources?uids=" + uids.join(','))
                break
            default:
                flash.message = "Choose one of the three update methods."
                redirect(action: 'syncScan')
        }
    }

    /**
     * Shows the progress and results of a synchronisation run started by the scan
     */
    @PermissionRequired(roles = ['gbifRegistrationRole','ROLE_ADMIN'], scopes = ['REQUIRED_SCOPES'])
    def syncStatus() {
        def run = gbifSyncService.status(params.loadGuid)
        if (!run) {
            response.sendError(404)
            return
        }
        if (params.format == 'json') {
            render(run as JSON)
            return
        }
        render(view: 'syncStatus', model: [run: run])
    }

    @JsonIgnoreProperties('metaClass')
    class GbifScanResponse {
        String loadGuid
        String trackingUrl
        ArrayList<Object> updates
        ArrayList<Object>  resources

    }
}
