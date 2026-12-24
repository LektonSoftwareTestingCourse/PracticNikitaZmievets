"""Build the Markdown trend from this run's JaCoCo artifacts and cached rows."""
import os
from pathlib import Path
import xml.etree.ElementTree as ET

MODULES = "gateway switch authorization card-management terminal-simulator merchant-acquirer transaction-logger".split()


def coverage(path):
    if not path.exists():
        return "—"
    counter = ET.parse(path).find("counter[@type='BRANCH']")
    if counter is None:
        return "—"
    hit, missed = int(counter.get("covered")), int(counter.get("missed"))
    return f"{100 * hit / (hit + missed):.2f}% ({hit}/{hit + missed})" if hit + missed else "—"


def main():
    env = os.environ
    url = f"{env['GITHUB_SERVER_URL']}/{env['GITHUB_REPOSITORY']}/actions/runs/{env['GITHUB_RUN_ID']}"
    run = f"[#{env['GITHUB_RUN_NUMBER']}]({url})"
    cells = [run, f"[Allure]({env['REPORT_URL']})"]
    cells += [coverage(Path(f"coverage/jacoco-report-{name}/jacoco.xml")) for name in MODULES]
    path = Path("previous/coverage.md")
    path.parent.mkdir(exist_ok=True)
    rows = [line for line in path.read_text(encoding="utf-8").splitlines()
            if line.startswith("| [#")] if path.exists() else []
    rows = [row for row in rows if not row.startswith(f"| {run} |")]
    rows.append("| " + " | ".join(cells) + " |")
    table = ["| CI | Report | " + " | ".join(MODULES) + " |", "|---" * len(cells) + "|", *rows[-10:]]
    if len(rows) >= 3:
        changes = []
        for i, module in enumerate(MODULES, 3):
            values = [row.split("|")[i].strip().split("%")[0] for row in rows[-3:]]
            if "—" not in values:
                delta = float(values[-1]) - float(values[0])
                changes.append(f"{module} {delta:+.2f} п.п.")
        if changes:
            table.extend(["", "Изменение за последние три запуска по модулям с полными данными — "
                          + ", ".join(changes) + " При изменении числа ветвей сравниваем и знаменатели. "
                          "Стабильный процент не исключает регрессию баланса и доставки событий."])
        measured = [(float(value.split("%")[0]), name) for name, value in zip(MODULES, cells[2:])
                    if value != "—"]
        if measured:
            low, name = min(measured)
            table.extend(["", f"Наименьшее покрытие в последнем запуске у {name} ({low:.2f}%). "
                          "В Terminal Simulator и Merchant Acquirer unit-тесты проверяют счётчики STAN, "
                          "в Logger — границы дат. Генерация платежей, расчёт комиссий и доставка событий "
                          "требуют отдельных проверок. Высокое покрытие Switch не гарантирует запись отказа "
                          "в журнал, что показал BR-003."])
    path.write_text("\n".join(table) + "\n", encoding="utf-8")
    print(path.read_text(encoding="utf-8"))
    strategy = Path("docs/practice-8/strategy.md")
    if strategy.exists() and len(rows) >= 3:
        before, section = strategy.read_text(encoding="utf-8").split("### Покрытие ветвей", 1)
        after = section.split("### Нагрузка", 1)[1]
        Path("strategy.md").write_text(
            before + "### Покрытие ветвей\n\n" + path.read_text(encoding="utf-8")
            + "\nПрочерк означает отсутствие данных JaCoCo.\n\n### Нагрузка" + after,
            encoding="utf-8")


if __name__ == "__main__":
    main()
