const input = document.querySelector("#search");
const results = document.querySelector("#results");

if (input && Array.isArray(window.sdkSearch)) {
    document.querySelector(".search").hidden = false;
    input.addEventListener("input", () => {
        results.replaceChildren();
        const query = input.value.trim().toLowerCase();
        if (!query) return;
        const words = query.split(/\s+/);
        const matches = window.sdkSearch.filter(entry => {
            const text = `${entry.label} ${entry.keywords}`.toLowerCase();
            return words.every(word => text.includes(word));
        });
        matches.sort((left, right) => rank(left.label) - rank(right.label));
        function rank(label) {
            const name = label.toLowerCase();
            return name === query ? 0 : name.startsWith(query) ? 1 : name.includes(query) ? 2 : 3;
        }
        if (matches.length === 0) {
            results.textContent = "No matching guides, operations, or types.";
            return;
        }
        const list = document.createElement("ul");
        for (const entry of matches.slice(0, 12)) {
            const item = document.createElement("li");
            const link = document.createElement("a");
            link.href = entry.url;
            link.textContent = entry.label;
            const section = document.createElement("small");
            section.textContent = entry.section;
            item.append(link, section);
            list.append(item);
        }
        results.append(list);
    });
    input.addEventListener("keydown", event => {
        if (event.key === "Escape") {
            input.value = "";
            results.replaceChildren();
        }
        if (event.key === "ArrowDown") results.querySelector("a")?.focus();
    });
}

if (navigator.clipboard?.writeText) {
    for (const block of document.querySelectorAll("pre > code")) {
        const button = document.createElement("button");
        button.className = "copy";
        button.type = "button";
        button.textContent = "Copy";
        button.addEventListener("click", async () => {
            try {
                await navigator.clipboard.writeText(block.textContent);
                button.textContent = "Copied";
            } catch {
                button.textContent = "Copy unavailable";
            }
        });
        block.before(button);
    }
}
