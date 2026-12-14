<%@ page contentType="text/html;charset=UTF-8" %>
<!DOCTYPE html>
<html>
<head>
    <meta name="layout" content="${grailsApplication.config.skin.layout}" />
    <title>Automatic GBIF update</title>
    <style>
        .sync-option { border: 1px solid #ddd; border-radius: 6px; padding: 15px; margin-bottom: 15px; }
        .sync-option h4 { margin-top: 0; }
        .sync-option p.sync-hint { color: #666; font-size: 0.9em; margin-bottom: 8px; }
        .sync-flash { padding: 10px 15px; border-radius: 4px; background: #fcf8e3; color: #8a6d3b; margin-bottom: 15px; }
        .sync-running { padding: 10px 15px; border-radius: 4px; background: #d9edf7; color: #31708f; margin-bottom: 15px; }
        .sync-list-tools { margin: 8px 0; }
        .sync-list-tools input[type=search] { width: 60%; display: inline-block; }
        .sync-list-count { color: #666; font-size: 0.9em; margin-left: 8px; }
        .sync-history td, .sync-history th { font-size: 0.9em; }
    </style>
</head>
<body>
<h1>Automatic GBIF update</h1>
<p class="lead">Reload the datasets that GBIF has republished since the last update. Each dataset keeps its original area.</p>

<g:if test="${activeRun}">
    <div class="sync-running">
        <strong>A GBIF sync is running:</strong> ${activeRun.label ?: 'synchronisation run'}
        (started <g:formatDate date="${activeRun.startedAt}" format="yyyy-MM-dd HH:mm" />).
        <g:link action="syncStatus" params="[loadGuid: activeRun.loadGuid]">View its progress</g:link>
    </div>
</g:if>

<g:if test="${flash.message}">
    <div class="sync-flash">${flash.message}</div>
</g:if>

<g:form action="launchScan" controller="gbif" method="get" id="sync-scan-form">
    <div class="sync-option">
        <label>
            <input type="radio" name="method" value="provider" id="method-provider" checked="checked" />
            <strong>1. One data provider</strong>
        </label>
        <p class="sync-hint">Updates every GBIF resource attached to the chosen provider.</p>
        <g:select name="providerUid" class="form-control" from="${providers}" optionKey="uid" optionValue="name"
                  noSelection="['':'Choose a data provider...']" />
    </div>

    <div class="sync-option">
        <label>
            <input type="radio" name="method" value="orphans" id="method-orphans" />
            <strong>2. Resources without a data provider</strong>
        </label>
        <p class="sync-hint">Only GBIF resources are listed, because only those can be updated from GBIF.
            Choose the ones to update, or use "Select all shown".</p>
        <div class="sync-list-tools">
            <input type="search" id="orphan-search" class="form-control" placeholder="Search by name or uid" />
            <button type="button" class="btn btn-default" id="orphan-select-all">Select all shown</button>
            <button type="button" class="btn btn-default" id="orphan-clear">Clear shown</button>
            <span class="sync-list-count" id="orphan-count"></span>
        </div>
        <select id="orphanUids" name="orphanUids" class="form-control" multiple="multiple" size="12">
            <g:each in="${orphans}" var="dr">
                <option value="${dr.uid}">${dr.name ?: dr.uid} (${dr.uid})</option>
            </g:each>
        </select>
    </div>

    <div class="sync-option">
        <label>
            <input type="radio" name="method" value="resources" id="method-resources" />
            <strong>3. Selected data resources</strong>
        </label>
        <p class="sync-hint">Hold Ctrl (or Cmd on a Mac) to select several resources, or search and use "Select all shown".</p>
        <div class="sync-list-tools">
            <input type="search" id="resource-search" class="form-control" placeholder="Search by name or uid" />
            <button type="button" class="btn btn-default" id="resource-select-all">Select all shown</button>
            <button type="button" class="btn btn-default" id="resource-clear">Clear shown</button>
            <span class="sync-list-count" id="resource-count"></span>
        </div>
        <select id="resourceUids" name="resourceUids" class="form-control" multiple="multiple" size="12">
            <g:each in="${resources}" var="dr">
                <option value="${dr.uid}">${dr.name ?: dr.uid} (${dr.uid})</option>
            </g:each>
        </select>
    </div>

    <div class="sync-option">
        <label>
            <input type="radio" name="method" value="all" id="method-all" />
            <strong>4. All data resources</strong>
        </label>
        <p class="sync-hint">Updates every resource that has a GBIF key, in one run. This can take hours.
            Currently <strong>${allCount}</strong> resource(s) match.</p>
    </div>

    <p>
        <button type="submit" class="btn btn-primary">Launch the update</button>
        <g:link controller="manage" action="list" class="btn btn-default">Back to data management</g:link>
    </p>
    <p><small>The update opens the progress page. It may take several minutes because GBIF prepares each download.</small></p>
</g:form>

<h2>Recent runs</h2>
<g:if test="${recentRuns}">
    <table class="table table-striped sync-history">
        <thead>
        <tr>
            <th>Started</th>
            <th>What</th>
            <th>Status</th>
            <th>Resources</th>
            <th></th>
        </tr>
        </thead>
        <tbody>
        <g:each in="${recentRuns}" var="run">
            <tr>
                <td><g:formatDate date="${run.startedAt}" format="yyyy-MM-dd HH:mm" /></td>
                <td>${run.label ?: 'Synchronisation run'}</td>
                <td>${run.status}</td>
                <td>${run.plan?.size() ?: 0}</td>
                <td><g:link action="syncStatus" params="[loadGuid: run.loadGuid]">Open</g:link></td>
            </tr>
        </g:each>
        </tbody>
    </table>
</g:if>
<g:else>
    <p>No run yet since the collectory was last started.</p>
</g:else>

<script type="text/javascript">
    (function () {
        var lists = [];

        function setupList(selectId, searchId, countId, selectAllId, clearId, radioId) {
            var select = document.getElementById(selectId);
            var search = document.getElementById(searchId);
            var counter = document.getElementById(countId);
            var radio = document.getElementById(radioId);
            var all = Array.prototype.map.call(select.options, function (o) {
                return { value: o.value, text: o.text };
            });
            var chosen = {};
            Array.prototype.forEach.call(select.options, function (o) {
                if (o.selected) { chosen[o.value] = true; }
            });

            function visible() {
                var q = search.value.trim().toLowerCase();
                return all.filter(function (item) {
                    return q === '' || item.text.toLowerCase().indexOf(q) !== -1;
                });
            }

            function updateCount() {
                counter.textContent = Object.keys(chosen).length + ' selected, ' + select.options.length + ' shown of ' + all.length;
            }

            function render() {
                select.innerHTML = '';
                visible().forEach(function (item) {
                    var o = document.createElement('option');
                    o.value = item.value;
                    o.text = item.text;
                    o.selected = !!chosen[item.value];
                    select.appendChild(o);
                });
                updateCount();
            }

            select.addEventListener('change', function () {
                Array.prototype.forEach.call(select.options, function (o) {
                    if (o.selected) { chosen[o.value] = true; } else { delete chosen[o.value]; }
                });
                if (radio) { radio.checked = true; }
                updateCount();
            });
            search.addEventListener('input', render);
            document.getElementById(selectAllId).addEventListener('click', function () {
                visible().forEach(function (item) { chosen[item.value] = true; });
                if (radio) { radio.checked = true; }
                render();
            });
            document.getElementById(clearId).addEventListener('click', function () {
                visible().forEach(function (item) { delete chosen[item.value]; });
                render();
            });

            render();
            lists.push({ select: select, chosen: chosen });
        }

        setupList('orphanUids', 'orphan-search', 'orphan-count', 'orphan-select-all', 'orphan-clear', 'method-orphans');
        setupList('resourceUids', 'resource-search', 'resource-count', 'resource-select-all', 'resource-clear', 'method-resources');

        // Each list posts all chosen uids, also the ones that the search hides.
        document.getElementById('sync-scan-form').addEventListener('submit', function (event) {
            var method = document.querySelector('input[name=method]:checked');
            if (method && method.value === 'all' &&
                !confirm('Update all ${allCount} data resources with a GBIF key? Each one is downloaded from GBIF in turn.')) {
                event.preventDefault();
                return;
            }
            var form = document.getElementById('sync-scan-form');
            lists.forEach(function (list) {
                var name = list.select.name;
                list.select.removeAttribute('name');
                Object.keys(list.chosen).forEach(function (uid) {
                    var input = document.createElement('input');
                    input.type = 'hidden';
                    input.name = name;
                    input.value = uid;
                    form.appendChild(input);
                });
            });
        });
    })();
</script>
</body>
</html>
