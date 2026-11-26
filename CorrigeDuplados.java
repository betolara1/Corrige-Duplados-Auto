import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Corrige desenhos DXF duplados: 37mm -> 18mm e 31mm -> 15mm.
 * Mesma regra do doFixFresa37to18 (main/dxf-tools.js).
 *
 *   java CorrigeDuplados.java                      (monitora PASTA_DESENHOS sem parar)
 *   java CorrigeDuplados.java "D:/Desenhos"        (monitora outra pasta)
 *   java CorrigeDuplados.java --uma-vez            (uma varredura e encerra)
 */
public class CorrigeDuplados {

    // ===================== CONFIGURACAO =====================
    /** Pasta onde os desenhos sao procurados (inclui as subpastas). Use barra dupla: \\ */
    private static final String PASTA_DESENHOS = "\\\\192.168.1.10\\DatabaseFolder\\Programas\\ATool\\Aspan\\ASPAN\\Default\\DXF_Nesting\\ESP";

    /** Copia o desenho corrigido para esta pasta (espelho). Deixe "" para desativar. */
    private static final String PASTA_ESPELHO = "";

    /** Guarda o original antes de corrigir. Deve ficar FORA da pasta de desenhos. "" desativa. */
    private static final String PASTA_BACKUP = "";

    /** Intervalo entre as varreduras. */
    private static final int INTERVALO_SEGUNDOS = 10;

    /** Ignora arquivos alterados ha menos que isso (podem estar sendo gravados). */
    private static final int ESPERA_ARQUIVO_SEGUNDOS = 3;
    // ========================================================

    private static final DateTimeFormatter HORA = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    /** Arquivos ja verificados: caminho -> "tamanho|data". So rele se mudar. */
    private final Map<Path, String> cache = new HashMap<>();

    private final Path raiz;

    private CorrigeDuplados(Path raiz) {
        this.raiz = raiz;
    }

    public static void main(String[] args) throws InterruptedException {
        boolean umaVez = false;
        String pasta = PASTA_DESENHOS;
        for (String arg : args) {
            if (arg.equals("--uma-vez")) {
                umaVez = true;
            } else {
                pasta = arg;
            }
        }

        Path raiz = Paths.get(pasta).toAbsolutePath().normalize();
        if (!PASTA_BACKUP.isEmpty() && Paths.get(PASTA_BACKUP).toAbsolutePath().normalize().startsWith(raiz)) {
            log("ERRO: PASTA_BACKUP nao pode ficar dentro da pasta de desenhos.");
            System.exit(1);
        }

        CorrigeDuplados corretor = new CorrigeDuplados(raiz);
        log("Monitorando: " + raiz);

        do {
            corretor.varrer();
            if (!umaVez) {
                Thread.sleep(INTERVALO_SEGUNDOS * 1000L);
            }
        } while (!umaVez);
    }

    private void varrer() {
        if (!Files.isDirectory(raiz)) {
            log("Pasta nao encontrada ou sem acesso: " + raiz);
            return;
        }
        Set<Path> vistos = new HashSet<>();
        try {
            Files.walkFileTree(raiz, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path arquivo, BasicFileAttributes attrs) {
                    if (arquivo.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".dxf")) {
                        vistos.add(arquivo);
                        processar(arquivo, attrs);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path arquivo, IOException e) {
                    log("Sem acesso: " + arquivo + " (" + e.getClass().getSimpleName() + ")");
                    return FileVisitResult.CONTINUE;
                }
            });
            cache.keySet().retainAll(vistos);
        } catch (IOException | RuntimeException e) {
            log("Erro na varredura: " + e);
        }
    }

    private void processar(Path arquivo, BasicFileAttributes attrs) {
        String assinatura = assinatura(attrs);
        if (assinatura.equals(cache.get(arquivo))) {
            return;
        }
        long idade = System.currentTimeMillis() - attrs.lastModifiedTime().toMillis();
        if (idade >= 0 && idade < ESPERA_ARQUIVO_SEGUNDOS * 1000L) {
            return; // tenta na proxima varredura
        }

        Path temporario = null;
        try {
            // ISO-8859-1 preserva cada byte do arquivo, seja ele ANSI ou UTF-8
            String conteudo = new String(Files.readAllBytes(arquivo), StandardCharsets.ISO_8859_1);
            String[] linhas = conteudo.split("\n", -1);

            // DXF incompleto (ainda sendo gravado): nao marca no cache e tenta de novo
            if (!terminaComEof(linhas)) {
                return;
            }
            if (!ehDuplado(linhas)) {
                cache.put(arquivo, assinatura);
                return;
            }

            int alteracoes = corrigir(linhas);
            if (alteracoes == 0) {
                cache.put(arquivo, assinatura);
                return;
            }

            if (!PASTA_BACKUP.isEmpty()) {
                Path backup = Paths.get(PASTA_BACKUP).resolve(raiz.relativize(arquivo));
                Files.createDirectories(backup.getParent());
                if (!Files.exists(backup)) {
                    Files.copy(arquivo, backup);
                }
            }

            temporario = arquivo.resolveSibling(arquivo.getFileName() + ".tmp");
            Files.write(temporario, String.join("\n", linhas).getBytes(StandardCharsets.ISO_8859_1));

            // alguem salvou o desenho enquanto era processado: nao sobrescreve
            if (!assinatura.equals(assinatura(Files.readAttributes(arquivo, BasicFileAttributes.class)))) {
                return;
            }
            substituir(temporario, arquivo);
            log("CORRIGIDO (" + alteracoes + " alteracoes): " + arquivo);

            copiarParaEspelho(arquivo);
            cache.put(arquivo, assinatura(Files.readAttributes(arquivo, BasicFileAttributes.class)));
        } catch (IOException e) {
            // arquivo em uso, rede caiu etc.: fica fora do cache e tenta de novo
            log("Falha em " + arquivo + ": " + e);
        } finally {
            if (temporario != null) {
                try {
                    Files.deleteIfExists(temporario);
                } catch (IOException e) {
                    log("Nao removeu o temporario: " + temporario);
                }
            }
        }
    }

    /** Duplado = primeiro PANEL com espessura 37/31, ou layer FRESA/USINAGEM 37/31. */
    private static boolean ehDuplado(String[] linhas) {
        for (String linha : linhas) {
            String texto = upper(linha);
            if (texto.equals("FRESA_12_37") || texto.equals("FRESA_12_31")
                    || texto.equals("USINAGEM_37") || texto.equals("USINAGEM_31")) {
                return true;
            }
        }
        int valor = linhaDaEspessura(linhas);
        return valor >= 0 && novoValor(linhas[valor].trim()) != null;
    }

    /** Indice da linha com o valor do codigo 39 do primeiro PANEL, ou -1. */
    private static int linhaDaEspessura(String[] linhas) {
        for (int i = 0; i < linhas.length; i++) {
            if (upper(linhas[i]).equals("PANEL")) {
                for (int j = i + 1; j < linhas.length && j < i + 20; j++) {
                    if (linhas[j].trim().equals("39")) {
                        return j + 1 < linhas.length ? j + 1 : -1;
                    }
                }
                return -1;
            }
        }
        return -1;
    }

    /** Altera as linhas e devolve quantas mudaram. */
    private static int corrigir(String[] linhas) {
        int alteracoes = 0;

        // 1. espessura do primeiro PANEL
        int espessura = linhaDaEspessura(linhas);
        if (espessura >= 0) {
            alteracoes += trocarValor(linhas, espessura);
        }

        // 2. codigos 30 e 39 abaixo de cada FRESA / USINAGEM
        for (int i = 0; i < linhas.length; i++) {
            String texto = upper(linhas[i]);
            if (!texto.contains("FRESA") && !texto.contains("USINAGEM")) {
                continue;
            }
            for (int j = i + 1; j < linhas.length - 1 && j < i + 20; j++) {
                String codigo = linhas[j].trim();
                if (codigo.equals("30") || codigo.equals("39")) {
                    alteracoes += trocarValor(linhas, j + 1);
                }
            }
        }

        // 3. nomes dos layers
        for (int i = 0; i < linhas.length; i++) {
            String texto = upper(linhas[i]);
            if (!texto.startsWith("FRESA_") && !texto.startsWith("USINAGEM_")) {
                continue;
            }
            if (texto.contains("37")) {
                linhas[i] = linhas[i].replace("37", "18");
                alteracoes++;
            } else if (texto.contains("31")) {
                linhas[i] = linhas[i].replace("31", "15");
                alteracoes++;
            }
        }
        return alteracoes;
    }

    /** Troca o valor da linha se for 37/31, mantendo espacos e fim de linha. */
    private static int trocarValor(String[] linhas, int i) {
        String atual = linhas[i].trim();
        String novo = novoValor(atual);
        if (novo == null) {
            return 0;
        }
        linhas[i] = linhas[i].replace(atual, novo);
        return 1;
    }

    private static String novoValor(String valor) {
        switch (valor) {
            case "37":  return "18";
            case "-37": return "-18";
            case "31":  return "15";
            case "-31": return "-15";
            default:    return null;
        }
    }

    private static boolean terminaComEof(String[] linhas) {
        for (int i = linhas.length - 1; i >= 0; i--) {
            String texto = upper(linhas[i]);
            if (!texto.isEmpty()) {
                return texto.equals("EOF");
            }
        }
        return false;
    }

    private static void substituir(Path origem, Path destino) throws IOException {
        try {
            Files.move(origem, destino, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(origem, destino, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void copiarParaEspelho(Path arquivo) {
        if (PASTA_ESPELHO.isEmpty()) {
            return;
        }
        try {
            Path pasta = Paths.get(PASTA_ESPELHO);
            Files.createDirectories(pasta);
            Files.copy(arquivo, pasta.resolve(arquivo.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log("Corrigido, mas NAO copiado para o espelho: " + arquivo + " (" + e + ")");
        }
    }

    private static String assinatura(BasicFileAttributes attrs) {
        return attrs.size() + "|" + attrs.lastModifiedTime().toMillis();
    }

    private static String upper(String linha) {
        return linha.trim().toUpperCase(Locale.ROOT);
    }

    private static void log(String mensagem) {
        System.out.println("[" + LocalDateTime.now().format(HORA) + "] " + mensagem);
    }
}
