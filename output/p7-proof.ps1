param([string]$run,[string]$dest)
$lines=Get-Content "output/$run.log"
$result=foreach($line in $lines) {
    if ($line -match '^\d{4}-.* POST |^\{.*"stan"|^\[INFO\] Tests run: .*Skipped: \d+$') {
        $line
    }
    if ($line -match '^\d{4}-.* DB (\d+) (.+)$') {
        $key=$Matches[1] + $Matches[2]
        if ($key -ne $prev) { $line }
        $prev=$key
        $last=$line
    }
}
$result
"Last DB observation: $last"
