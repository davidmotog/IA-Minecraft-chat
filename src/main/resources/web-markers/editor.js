(() => {
    const script = document.currentScript;
    if (!script || document.getElementById("mcia-map-tools")) return;
    const base = new URL("./", script.src);
    const css = document.createElement("link");
    css.rel = "stylesheet";
    css.href = new URL("editor.css", base);
    document.head.append(css);

    const tools = document.createElement("aside");
    tools.id = "mcia-map-tools";
    tools.innerHTML = `
        <p class="mcia-status" role="status" hidden></p>
        <button type="button" class="mcia-add">Añadir marcador</button>
        <button type="button" class="mcia-logout" hidden>Cerrar sesión</button>
        <dialog class="mcia-dialog" aria-labelledby="mcia-title">
            <div class="mcia-header"><h2 id="mcia-title">Añadir marcador</h2>
                <button type="button" class="mcia-close" aria-label="Cerrar">×</button>
            </div>
            <form class="mcia-login" hidden>
                <p>Escribe <code>/ia mapa</code> dentro del juego y pega el código que recibas.</p>
                <label>Código <input name="code" type="password" autocomplete="off"
                    maxlength="24" required spellcheck="false"></label>
                <button type="submit">Entrar con mi cuenta</button>
            </form>
            <form class="mcia-marker" hidden>
                <p class="mcia-coords"></p>
                <label>Nombre <input name="label" maxlength="80" required></label>
                <div class="mcia-fields">
                    <label>Altura Y <input name="y" type="number" step="1" required></label>
                    <label>Icono <select name="icon"><option value="POINT">Punto</option>
                        <option value="TREE">Árbol</option><option value="TRIDENT">Tridente</option>
                        <option value="CAUTION">Aviso</option></select></label>
                </div>
                <button type="submit">Guardar en los dos mapas</button>
            </form>
            <p class="mcia-error" role="alert" hidden></p>
        </dialog>`;
    document.body.append(tools);

    const dialog = tools.querySelector("dialog");
    const login = tools.querySelector(".mcia-login");
    const form = tools.querySelector(".mcia-marker");
    const add = tools.querySelector(".mcia-add");
    const logout = tools.querySelector(".mcia-logout");
    const status = tools.querySelector(".mcia-status");
    const error = tools.querySelector(".mcia-error");
    const height = form.elements.y;
    let selecting = false;
    let selected;

    async function api(route, payload) {
        const options = { credentials: "same-origin", cache: "no-store" };
        if (payload) Object.assign(options, {
            method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(payload)
        });
        const result = await fetch(new URL(route, base), options);
        const body = await result.json().catch(() => ({}));
        if (!result.ok) throw new Error(body.message || "El editor no está disponible.");
        return body;
    }

    function tell(message, target = status) {
        target.textContent = message;
        target.hidden = !message;
    }

    function selectPoint(active) {
        selecting = active;
        add.textContent = active ? "Cancelar selección" : "Añadir marcador";
        document.body.classList.toggle("mcia-placing", active);
        tell(active ? "Haz clic sobre el terreno para elegir el punto." : "");
    }

    function showPanel(panel) {
        login.hidden = panel !== login;
        form.hidden = panel !== form;
        tell("", error);
        dialog.showModal();
        panel.querySelector("input").focus();
    }

    const names = {
        overworld: "Overworld",
        the_nether: "Nether",
        the_end: "End"
    };

    function dimension(id) {
        if (["world", "minecraft:overworld"].includes(id)) return "overworld";
        if (["world_nether", "world_the_nether", "world_nether_caves", "world_nether_caves_2d",
            "world_the_nether_caves", "world_the_nether_caves_2d", "minecraft:the_nether"].includes(id)) {
            return "the_nether";
        }
        if (["world_the_end", "world_end", "minecraft:the_end"].includes(id)) return "the_end";
        return null;
    }

    function coordinates() {
        const y = height.valueAsNumber;
        if (!Number.isFinite(y)) return null;
        const point = selected.at(y);
        if (!point || !Number.isFinite(point.x) || !Number.isFinite(point.z)) return null;
        return { world: selected.world, x: Math.floor(point.x), y, z: Math.floor(point.z) };
    }

    function describe() {
        const point = coordinates();
        tools.querySelector(".mcia-coords").textContent = point
            ? `${names[point.world]} · X ${point.x} · Y ${point.y} · Z ${point.z}` : "Indica una altura válida.";
    }

    function picked(world, y, at) {
        if (!selecting) return;
        if (!world) { tell("Este mapa no tiene una dimensión compatible."); return; }
        selectPoint(false);
        selected = { world, at };
        form.reset();
        height.value = Math.floor(y);
        describe();
        showPanel(form);
    }

    function listen(attempt = 0) {
        const dyn = window.dynmap;
        const blue = window.bluemap;
        if (dyn?.map?.on) {
            dyn.map.on("click", event => {
                if (!selecting) return;
                const world = dimension(dyn.world?.name);
                const projection = dyn.getProjection();
                const roof = (dyn.maptype?.options?.name || dyn.maptype?.name) === "roof";
                picked(world, world === "the_nether" && roof ? 129 : 64,
                    y => projection.fromLatLngToLocation(event.latlng, y));
            });
            return;
        }
        if (blue?.events?.addEventListener) {
            blue.events.addEventListener("bluemapMapInteraction", event => {
                if (!selecting) return;
                const point = event.detail?.hit?.point;
                if (!point || !Number.isFinite(point.y)) { tell("Haz clic sobre un bloque visible."); return; }
                const world = dimension(blue.mapViewer?.map?.data?.id);
                picked(world, point.y + 0.001, () => point);
            });
            return;
        }
        if (attempt < 80) window.setTimeout(() => listen(attempt + 1), 250);
    }

    add.addEventListener("click", async () => {
        if (selecting) { selectPoint(false); return; }
        add.disabled = true;
        try {
            const current = await api("session");
            logout.hidden = !current.signedIn;
            if (current.signedIn) selectPoint(true);
            else showPanel(login);
        } catch (failure) { tell(failure.message); }
        finally { add.disabled = false; }
    });
    logout.addEventListener("click", async () => {
        try { await api("logout", {}); logout.hidden = true; selectPoint(false); tell("Sesión cerrada."); }
        catch (failure) { tell(failure.message); }
    });
    login.addEventListener("submit", async event => {
        event.preventDefault();
        const submit = login.querySelector("button");
        submit.disabled = true;
        try {
            await api("login", { code: login.elements.code.value.trim() });
            login.reset();
            dialog.close();
            logout.hidden = false;
            selectPoint(true);
        } catch (failure) { tell(failure.message, error); }
        finally { submit.disabled = false; }
    });
    form.addEventListener("submit", async event => {
        event.preventDefault();
        const target = coordinates();
        if (!target) { describe(); return; }
        const submit = form.querySelector("button");
        submit.disabled = true;
        try {
            const result = await api("marker", { ...target, label: form.elements.label.value, icon: form.elements.icon.value });
            dialog.close();
            tell(result.message);
        } catch (failure) { tell(failure.message, error); }
        finally { submit.disabled = false; }
    });
    height.addEventListener("input", describe);
    tools.querySelector(".mcia-close").addEventListener("click", () => dialog.close());
    document.addEventListener("keydown", event => {
        if (event.key === "Escape" && selecting) selectPoint(false);
    });
    listen();
})();
