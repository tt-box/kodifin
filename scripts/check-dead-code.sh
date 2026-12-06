#!/usr/bin/env bash
# Code mort que le compilateur Kotlin ne signale pas : imports inutilisés, déclarations
# privées jamais référencées dans leur fichier (hors commentaires), déclarations internal
# jamais référencées dans le dépôt. detekt n'a pas de version stable compatible avec
# Kotlin 2.4. Usage réel invisible (réflexion, outil) : @Suppress("unused") justifié.
set -euo pipefail
cd "$(dirname "$0")/.."
exec perl -x "$0"
#!perl
use strict; use warnings;

my @files = sort split /\0/, qx{find . -path "*/build" -prune -o -path "./.*" -prune -o -path "*/src/*" -name "*.kt" -print0};
die "::error::Aucun fichier Kotlin trouvé\n" unless @files;
my @others = split /\0/, qx{find . -path "*/build" -prune -o -path "./.*" -prune -o "(" -name "*.java" -o -name "*.xml" -o -name "*.kts" ")" -print0};

# Opérateurs et conventions appelés sans leur nom (délégués, opérateurs, déstructuration).
my %implicit = map { $_ => 1 } qw(getValue setValue provideDelegate invoke get set contains
  iterator next hasNext plus minus times div rem rangeTo rangeUntil unaryPlus unaryMinus not inc dec
  plusAssign minusAssign timesAssign divAssign remAssign compareTo equals hashCode toString);
$implicit{"component$_"} = 1 for 1 .. 9;
# Annotations qui rendent une déclaration utilisée par un outil ou par réflexion.
my $keep = qr/\@(?:Preview|Suppress\("unused"|Keep\b|JvmStatic|JvmField|Serializable|SerialName|AppFunction)/;

sub slurp { my ($f) = @_; open my $fh, "<:encoding(UTF-8)", $f or die "$f: $!"; local $/; my $t = <$fh>; close $fh; $t }
# Commentaires retirés (lignes conservées) : une déclaration citée seulement en KDoc reste morte.
sub strip {
  my ($t) = @_;
  $t =~ s{("""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])+'|//[^\n]*|/\*[\s\S]*?\*/)}{ my $m = $1; $m =~ m{^/[/*]} ? ($m =~ tr/\n//cdr) : $m }ge;
  $t;
}
my %text = map { $_ => strip(slurp($_)) } @files;
my %repoCount;
for my $t (values %text, map { slurp($_) } @others) { $repoCount{$1}++ while $t =~ /(\w+)/g }

my @problems;
for my $f (@files) {
  my $t = $text{$f};
  my %count; $count{$1}++ while $t =~ /(\w+)/g;
  my @raw = split /\n/, slurp($f), -1;
  my @lines = split /\n/, $t, -1;
  # Un import cité seulement en KDoc ([Nom]) sert au lien : texte brut.
  my $body = join "\n", grep { !/^import\s/ } @raw;
  for my $i (0 .. $#lines) {
    my $l = $lines[$i];
    if ($l =~ /^import\s+([\w.]+)(?:\s+as\s+(\w+))?\s*$/) {
      my $name = $2 // (split /\./, $1)[-1];
      push @problems, "$f:" . ($i + 1) . ": import inutilisé $1" unless $implicit{$name} || $body =~ /\b\Q$name\E\b/;
      next;
    }
    next unless $l =~ /\b(private|internal)\s+(?:(?:inline|suspend|const|tailrec|infix|data|enum|sealed|inner|abstract|open|lateinit|value|annotation)\s+)*(fun|val|var|class|object|interface|typealias)\s+(.*)/;
    my ($vis, $kind, $rest) = ($1, $2, $3);
    my $name;
    if ($kind eq "fun") { ($name) = $rest =~ /(\w+)\s*\(/ }
    elsif ($kind eq "val" || $kind eq "var") { next if $rest =~ /^\(/; ($name) = $rest =~ /^(?:[^:=(]*\.)?(\w+)/ }
    else { ($name) = $rest =~ /^(\w+)/ }
    next if !defined $name || $implicit{$name} || $l =~ /\boverride\b/;
    # Annotations portées par la ligne ou les lignes qui la précèdent.
    my $ann = $raw[$i]; my $j = $i - 1;
    while ($j >= 0 && $raw[$j] =~ m{^\s*(\@|//|\*|/\*\*)}) { $ann .= "\n" . $raw[$j]; $j--; }
    next if $ann =~ $keep;
    if ($vis eq "private") {
      push @problems, "$f:" . ($i + 1) . ": $kind privé inutilisé $name" if $count{$name} == 1;
    } elsif ($repoCount{$name} == 1) {
      push @problems, "$f:" . ($i + 1) . ": $kind internal inutilisé $name";
    }
  }
}
if (@problems) {
  print "::error::Code mort détecté :\n", map { "$_\n" } @problems;
  exit 1;
}
print "OK : aucun code mort détecté (", scalar @files, " fichiers Kotlin).\n";
