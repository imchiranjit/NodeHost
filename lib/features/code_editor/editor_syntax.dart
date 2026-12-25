import 'package:re_editor/re_editor.dart';
import 'package:re_highlight/languages/bash.dart';
import 'package:re_highlight/languages/css.dart';
import 'package:re_highlight/languages/ini.dart';
import 'package:re_highlight/languages/javascript.dart';
import 'package:re_highlight/languages/json.dart';
import 'package:re_highlight/languages/markdown.dart';
import 'package:re_highlight/languages/scss.dart';
import 'package:re_highlight/languages/sql.dart';
import 'package:re_highlight/languages/typescript.dart';
import 'package:re_highlight/languages/xml.dart';
import 'package:re_highlight/languages/yaml.dart';
import 'package:re_highlight/styles/atom-one-dark.dart';
import 'package:re_highlight/styles/atom-one-light.dart';

class EditorSyntax {
  EditorSyntax(String path, String text) {
    final basename = path.split('/').last.toLowerCase();
    final extension =
        basename.startsWith('.env.') ? 'env' : basename.split('.').last;
    final selected = switch (extension) {
      'js' || 'mjs' || 'cjs' => ('JavaScript', langJavascript),
      'jsx' => ('JSX', langJavascript),
      'ts' => ('TypeScript', langTypescript),
      'tsx' => ('TSX', langTypescript),
      'json' => ('JSON', langJson),
      'html' => ('HTML', langXml),
      'xml' => ('XML', langXml),
      'css' => ('CSS', langCss),
      'scss' => ('SCSS', langScss),
      'md' => ('Markdown', langMarkdown),
      'yml' || 'yaml' => ('YAML', langYaml),
      'toml' => ('TOML', langIni),
      'ini' => ('INI', langIni),
      'env' => ('.env', langIni),
      'sh' => ('Shell', langBash),
      'sql' => ('SQL', langSql),
      _ when text.startsWith('#!') && text.split('\n').first.contains('sh') => (
          'Shell',
          langBash
        ),
      _ when text.startsWith('#!') && text.split('\n').first.contains('node') =>
        ('JavaScript', langJavascript),
      _ => ('Plain text', null),
    };
    name = selected.$1;
    final mode = selected.$2;
    light = mode == null
        ? null
        : CodeHighlightTheme(
            languages: {
              name: CodeHighlightThemeMode(mode: mode, maxLineLength: 8192)
            },
            theme: atomOneLightTheme,
          );
    dark = mode == null
        ? null
        : CodeHighlightTheme(
            languages: {
              name: CodeHighlightThemeMode(mode: mode, maxLineLength: 8192)
            },
            theme: atomOneDarkTheme,
          );
  }

  late final String name;
  late final CodeHighlightTheme? light, dark;
}
