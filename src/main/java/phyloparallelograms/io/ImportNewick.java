/*
 * ImportNewick.java Copyright (C) 2026 Daniel H. Huson
 *
 *  (Some files contain contributions from other authors, who are then mentioned separately.)
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 *
 */

package phyloparallelograms.io;

import javafx.application.Platform;
import jloda.fx.util.RunAfterAWhile;
import jloda.fx.windownotifications.WindowNotifications;
import jloda.phylo.CommentData;
import jloda.phylo.NewickIO;
import jloda.phylo.PhyloTree;
import jloda.util.FileUtils;
import jloda.util.StringUtils;
import phyloparallelograms.window.MainWindow;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * newick import
 * Daniel Huson, 8.2024, 12.2026
 */
public class ImportNewick {
	/**
	 * import from file
	 *
	 * @param fileName file
	 * @param window   the window to import into
	 * @throws IOException
	 */
	public static void apply(MainWindow window, String fileName) throws IOException {
		try (var r = new BufferedReader(FileUtils.getReaderPossiblyZIPorGZIP(fileName))) {
			apply(window, r, true);
		}
	}

	/**
	 * import from file
	 *
	 * @param files  files to load
	 * @param window the window to import into
	 */
	public static void apply(MainWindow window, Collection<File> files) {
		var warnings = 0;
		var count = 0;
		for (var file : files) {
			try {
				count += apply(window, new BufferedReader(new FileReader(file)), false);
			} catch (IOException e) {
				if (warnings++ == 0) {
					WindowNotifications.showError(window.getController().getCenterAnchorPane(), "Failed to open file %s: %s".formatted(file.getName(), e.getMessage()));
				}
			}
		}
		if (count > 0)
			WindowNotifications.showInfo(window.getController().getCenterAnchorPane(), "Imported %d %s".formatted(count, count == 1 ? "phylogeny" : "phylogenies"));
	}

	/**
	 * import from a buffered reader
	 *
	 * @param window window
	 * @param r      reader
	 * @throws IOException
	 */
	public static int apply(MainWindow window, BufferedReader r, boolean showInfoMessage) throws IOException {
		var phylogenies = apply(r);
		var areTrees = phylogenies.stream().noneMatch(t -> t.nodeStream().anyMatch(v -> v.getInDegree() > 1));
		var document = window.getDocument();

		var count = 0;

		if (areTrees) {
			if (!document.hasTrees())
				document.clear();
			var names = new ArrayList<String>();
			for (var tree : phylogenies) {
				if (tree.getName() == null || tree.getName().isBlank()) {
					tree.setName("T%03d".formatted(++count));
				}
				tree.setName(StringUtils.getUniqueName(tree.getName(), names));
				names.add(tree.getName());
			}
			document.addTrees(phylogenies);
			Platform.runLater(() -> {
				RunAfterAWhile.applyInFXThread("RunRecomputeNetwork", () -> {
					window.getUndoManager().clear();
					window.getPresenter().runRecomputeNetwork();
				});
			});
		} else {
			document.clear();
			var names = new ArrayList<String>();
			for (var network : phylogenies) {
				if (network.getName() == null || network.getName().isBlank()) {
					network.setName("N%03d".formatted(++count));
				}
				network.setName(StringUtils.getUniqueName(network.getName(), names));
				names.add(network.getName());
			}
			document.addNetworks(phylogenies);
			Platform.runLater(() -> {
				window.getPresenter().runUpdateNetworkDrawing();
			});
		}
		// count has only numbered the phylogenies that came without a name
		var imported = phylogenies.size();
		if (showInfoMessage)
			WindowNotifications.showInfo(window.getController().getCenterAnchorPane(), "Imported %d %s".formatted(imported, imported == 1 ? "phylogeny" : "phylogenies"));
		return imported;
	}

	/**
	 * import from a buffered reader
	 *
	 * @param r reader
	 * @return set of new nodes
	 * @throws IOException if the text cannot be parsed, or if a taxon occurs more than once in a phylogeny
	 */
	public static List<PhyloTree> apply(BufferedReader r) throws IOException {
		var phylogenies = new ArrayList<PhyloTree>();
		var newickIO = new NewickIO();
		newickIO.setNewickNodeCommentConsumer(CommentData.createDataNodeConsumer());
		newickIO.setNewickEdgeCommentConsumer(CommentData.createDataEdgeConsumer());

		while (r.ready()) {
			var line = r.readLine();
			if (line == null)
				break;
			if (!line.isBlank() && line.trim().startsWith("(")) {
				var tree = new PhyloTree();
				newickIO.parseBracketNotation(tree, line, true, false);
				phylogenies.add(tree);

				for (var e : tree.edges()) {
					if (e.getTarget().getInDegree() > 1)
						System.err.println(e + ": " + e.getData());
				}
			}
		}
		checkTaxaOccurOnce(phylogenies);
		return phylogenies;
	}

	/**
	 * rejects phylogenies in which a taxon labels more than one leaf. The trees are related to each other by their
	 * taxa, so such a tree cannot be placed in a network, and the network algorithm fails on it
	 *
	 * @param phylogenies trees or networks, in the order in which they were read; an entry may be null
	 * @throws IOException names the first phylogeny for which this is so, and the taxon
	 */
	public static void checkTaxaOccurOnce(List<PhyloTree> phylogenies) throws IOException {
		String message = null;
		var others = 0;
		var number = 0;
		for (var phylogeny : phylogenies) {
			number++;
			if (phylogeny != null) {
				var occurrences = new LinkedHashMap<String, Integer>();
				for (var v : phylogeny.nodes()) {
					if (v.isLeaf() && phylogeny.getLabel(v) != null) // the taxa are the labels of the leaves, as in Document.setTaxa
						occurrences.merge(phylogeny.getLabel(v), 1, Integer::sum);
				}
				var repeated = occurrences.entrySet().stream().filter(entry -> entry.getValue() > 1).findFirst();
				if (repeated.isPresent()) {
					if (message == null) {
						var isNetwork = phylogeny.nodeStream().anyMatch(v -> v.getInDegree() > 1);
						var name = (phylogeny.getName() != null && !phylogeny.getName().isBlank() ? " ('%s')".formatted(phylogeny.getName()) : "");
						message = "%s %d%s contains the taxon '%s' %d times. A taxon may occur only once in a %s"
								.formatted(isNetwork ? "Network" : "Tree", number, name, repeated.get().getKey(), repeated.get().getValue(), isNetwork ? "network" : "tree");
					} else
						others++;
				}
			}
		}
		if (message != null)
			throw new IOException(message + (others > 0 ? " (the same holds for %d more)".formatted(others) : "") + ". Nothing was imported");
	}
}
