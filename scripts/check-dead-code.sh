#!/usr/bin/env bash
# Code mort que le compilateur Kotlin ne signale pas : imports inutilisés, déclarations
# privées jamais référencées dans leur fichier (hors commentaires), déclarations internal
# jamais référencées dans le dépôt, déclarations publiques (hors paramètres de constructeur,
# overrides et API des interfaces) qu'aucune source de production ne référence, en
# distinguant celles que seuls les tests utilisent. Comptage par nom : un homonyme masque
# une déclaration morte, jamais l'inverse. detekt n'a pas de version stable compatible avec
# Kotlin 2.5. Usage réel invisible (réflexion, outil) : @Suppress("unused") justifié.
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
# Déclarations publiques sans usage de production assumé, par fichier.
my %allowPublic = map { $_ => 1 } (
);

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
my $testPath = qr{/src/(?:test|testFixtures|androidTest)\w*/};
my (%mainCount, %testCount);
for my $f (@files, @others) {
  my $t = $text{$f} // slurp($f);
  my $c = $f =~ $testPath ? \%testCount : \%mainCount;
  $c->{$1}++ while $t =~ /(\w+)/g;
}
# Chaînes vidées (délimiteurs gardés) : seules les accolades et parenthèses du code comptent.
sub blank {
  my ($t) = @_;
  $t =~ s{("""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])+')}{ my $m = $1; $m =~ s/[^\n]/ /g; $m }ge;
  $t;
}
my $mods = qr/(?:(?:public|open|abstract|final|inline|suspend|const|tailrec|infix|operator|data|enum|sealed|inner|lateinit|value|annotation|external)\s+)*/;

my @problems;
for my $f (@files) {
  my $t = $text{$f};
  my %count; $count{$1}++ while $t =~ /(\w+)/g;
  my @raw = split /\n/, slurp($f), -1;
  my @lines = split /\n/, $t, -1;
  my @code = split /\n/, blank($t), -1;
  my $public = $f !~ $testPath;
  # Pile des blocs ouverts : "type" (corps de classe/objet), "interface", "other" (fonction, lambda…).
  my (@stack, $pending); my $parens = 0;
  # Un import cité seulement en KDoc ([Nom]) sert au lien : texte brut.
  my $body = join "\n", grep { !/^import\s/ } @raw;
  for my $i (0 .. $#lines) {
    my $l = $lines[$i];
    if ($l =~ /^import\s+([\w.]+)(?:\s+as\s+(\w+))?\s*$/) {
      my $name = $2 // (split /\./, $1)[-1];
      push @problems, "$f:" . ($i + 1) . ": import inutilisé $1" unless $implicit{$name} || $body =~ /\b\Q$name\E\b/;
      next;
    }
    my $atTypeLevel = !grep { $_ eq "other" } @stack;
    my $inInterface = @stack && $stack[-1] eq "interface";
    my $depth0 = $parens;
    for my $tok ($code[$i] =~ /(\b(?:class|interface|object|fun|val|var|init|get|set)\b|[{}()])/g) {
      if ($tok eq "{") { push @stack, $pending // "other"; undef $pending }
      elsif ($tok eq "}") { pop @stack }
      elsif ($tok eq "(") { $parens++ }
      elsif ($tok eq ")") { $parens-- if $parens > 0 }
      elsif ($tok eq "class" || $tok eq "object") { $pending = "type" }
      elsif ($tok eq "interface") { $pending = ($pending // "") eq "fun" ? "type" : "interface" }
      elsif ($tok eq "fun") { $pending = "fun" }
      else { $pending = "other" }
    }
    if ($public && $atTypeLevel && !$inInterface && $depth0 == 0
        && $l =~ /^\s*(?:\@\w+(?:\([^)]*\))?\s+)*$mods(fun|val|var|class|object|interface|typealias)\s+(.*)/) {
      my ($kind, $rest) = ($1, $2);
      my $name;
      if ($kind eq "fun" && $rest =~ /^interface\s+(\w+)/) { ($kind, $name) = ("interface", $1) }
      elsif ($kind eq "fun") { ($name) = $rest =~ /(\w+)\s*\(/ }
      elsif ($kind eq "val" || $kind eq "var") { ($name) = $rest =~ /^(?:[^:=(]*\.)?(\w+)/ unless $rest =~ /^\(/ }
      else { ($name) = $rest =~ /^(\w+)/ }
      my $ann = $raw[$i]; my $j = $i - 1;
      while ($j >= 0 && $raw[$j] =~ m{^\s*(\@|//|\*|/\*\*)}) { $ann .= "\n" . $raw[$j]; $j--; }
      my $base = (split m{/}, $f)[-1];
      if (defined $name && !$implicit{$name} && $ann !~ $keep && !$allowPublic{"$base:$name"}
          && ($mainCount{$name} // 0) == 1) {
        push @problems, "$f:" . ($i + 1) . ": $kind public " . (($testCount{$name} // 0) ? "utilisé seulement par les tests" : "inutilisé") . " $name";
      }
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
