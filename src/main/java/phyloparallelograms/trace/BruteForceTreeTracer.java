/*
 * BruteForceTreeTracer.java Copyright (C) 2026 Daniel H. Huson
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

package phyloparallelograms.trace;

import jloda.graph.DAGTraversals;
import jloda.graph.Edge;
import jloda.graph.Node;
import jloda.graph.NodeArray;
import jloda.phylo.PhyloTree;
import jloda.util.*;
import jloda.util.progress.ProgressListener;
import jloda.util.progress.ProgressSilent;
import phyloparallelograms.algorithm.FilterTrees;
import phyloparallelograms.window.TreeRecord;
import splitstree6.data.TaxaBlock;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static phyloparallelograms.trace.TreeTrace.getTT;
import static phyloparallelograms.trace.TreeTrace.setTT;

/**
 * traces input trees through a rooted phylogenetic network by brute force.
 * <p>
 * The network carries <em>tree-trace</em> ({@code TT}) annotations: every node and edge stores a {@link BitSet}
 * of the ids of the input trees that pass through it (see {@link TreeTrace}; these are written out as
 * {@code [&TT=..]} Newick comments and used downstream to highlight each tree). This class fills in those
 * annotations for any tree that is marked <em>shown</em> but is not yet recorded on the network, i.e. whose id is
 * on none of its nodes.
 * <p>
 * A tree displayed by the network is obtained by choosing, at each reticulation node (in-degree &gt; 1), exactly
 * one of its incoming edges. The algorithm goes through the Cartesian product of these choices -- every
 * embedded tree -- and marks an untraced input tree on the first choice whose embedded tree matches it. Trees are
 * compared by their hardwired clusters (the set of taxa below each node), not by topology directly.
 * <ol>
 *     <li>collect the shown rows whose id is on no node of the network and that have not been searched for in this
 *     network before;</li>
 *     <li>if the network has no {@code TT} annotation yet, initialise the root, the leaves and the reticulate
 *     edges with empty sets and clear all other node/edge data;</li>
 *     <li>number the choices of one incoming edge per reticulation ({@link #choice}) and test them in parallel,
 *     block by block, so that only the choices being tested are in memory; at most {@link #MAX_CHOICES} are
 *     tested;</li>
 *     <li>for each choice, extract the clusters of the embedded tree (following only tree edges plus the chosen
 *     reticulate edges) and, for each untraced tree (optionally pre-filtered by confidence), test
 *     whether the tree's clusters are all compatible -- pairwise disjoint or nested -- with those clusters,
 *     restricting the network's clusters to the tree's taxa when the tree spans fewer taxa. A match means the
 *     tree is displayed under this choice. The matching choice with the smallest number is used: the tree's id
 *     is set on the root, on the leaves it contains and on the chosen reticulate edges, and then pushed up
 *     through the internal nodes;</li>
 *     <li>finally {@link CompleteTreeTrace} propagates the leaf and edge sets to every remaining node and edge.</li>
 * </ol>
 * The number of embedded trees is the product of the reticulation in-degrees, so the cost is exponential in the
 * number of reticulations -- hence "brute force"; the work is spread across cores over the choices.
 * <p>
 * A tree that no choice matches is remembered as {@link Untraced#NotContained}, and one for which the search ended
 * at the bound, or was canceled, as {@link Untraced#SearchStopped}. Such a tree is not searched for again in the
 * same network, and the legend says why it is not drawn. Until 12.2026 all choices were listed before the first
 * was tested, which exhausted a heap of 4 GB at 25 reticulations, and a tree that PhyloFusion had traced from a
 * node below the root (a tree on a part of the taxa) was searched for again and drawn along a second path.
 * <p>
 * Daniel Huson, 3.2026, 12.2026
 */
public class BruteForceTreeTracer {
	/**
	 * the most choices of reticulate edges that are tested in one network. Twenty-one binary reticulations can be
	 * searched completely; with more, the search stops here and the tree is reported as not found. Testing this
	 * many choices for one tree on 53 taxa took 8 to 10 s on a machine with 18 cores (12.2026)
	 */
	public static final long MAX_CHOICES = 1L << 21;

	private static final int BLOCK_SIZE = 4096;

	/**
	 * why a shown tree is not traced through a network
	 */
	public enum Untraced {
		/**
		 * all choices were tested and none gives the tree
		 */
		NotContained("not in scaffold", "The scaffold, which is the network computed from the trees ticked under Scaffold, does not contain this tree, so it is not drawn. To include it, tick Scaffold for it and compute the scaffold again."),
		/**
		 * the search ended at {@link #MAX_CHOICES}, or was canceled, before all choices were tested
		 */
		SearchStopped("not found", "The search for this tree in the scaffold was stopped before all combinations of reticulate edges had been tried, so it is not drawn. To include it, tick Scaffold for it and compute the scaffold again.");

		private final String note;
		private final String explanation;

		Untraced(String note, String explanation) {
			this.note = note;
			this.explanation = explanation;
		}

		/**
		 * @return a few words to show beside the name of the tree
		 */
		public String getNote() {
			return note;
		}

		/**
		 * @return a sentence saying why the tree is not drawn and what to do about it
		 */
		public String getExplanation() {
			return explanation;
		}
	}

	/**
	 * the shown trees that a call of {@link #apply} searched for and did not find
	 *
	 * @param notContained  trees that the network does not contain
	 * @param searchStopped trees for which the search ended before all choices were tested
	 * @param choicesTested the number of choices tested, unless canceled
	 * @param choices       the number of choices that the network has
	 * @param canceled      the user canceled the search
	 */
	public record Report(List<TreeRecord> notContained, List<TreeRecord> searchStopped, long choicesTested, double choices, boolean canceled) {
		/**
		 * what to tell the user
		 *
		 * @return message, or null, if there is nothing to tell
		 */
		public String getMessage() {
			var buf = new StringBuilder();
			if (!notContained.isEmpty()) {
				var one = (notContained.size() == 1);
				buf.append("Not drawn: %s. The scaffold, which is the network computed from the trees ticked under Scaffold, does not contain %s. To include %s, tick Scaffold for %s and compute the scaffold again."
						.formatted(names(notContained), one ? "this tree" : "these trees", one ? "it" : "them", one ? "it" : "them"));
			}
			if (!searchStopped.isEmpty() && !canceled) {
				var one = (searchStopped.size() == 1);
				if (!buf.isEmpty())
					buf.append(" ");
				buf.append("Not drawn: %s. The search for %s in the scaffold was stopped after %,d of %s combinations of reticulate edges. To include %s, tick Scaffold for %s and compute the scaffold again."
						.formatted(names(searchStopped), one ? "this tree" : "these trees", choicesTested, choices < 1e15 ? "%,.0f".formatted(choices) : "%.1e".formatted(choices), one ? "it" : "them", one ? "it" : "them"));
			}
			return buf.isEmpty() ? null : buf.toString();
		}

		private static String names(List<TreeRecord> records) {
			var names = records.stream().limit(3).map(r -> "'" + r.getName() + "'").collect(Collectors.joining(", "));
			return records.size() <= 3 ? names : "%d trees (%s, ...)".formatted(records.size(), names);
		}
	}

	/**
	 * a tree to be searched for
	 */
	private record Candidate(TreeRecord record, Set<BitSet> clusters, BitSet taxa) {
		int id() {
			return record.getId();
		}
	}

	// the trees that were searched for in a network and not found. Kept so that the search is not run again each
	// time the drawing is updated, and so that the legend can say why a tree is not drawn. This is not saved with
	// the document: a network that is computed anew, or loaded from a file, is searched once.
	private static final Map<PhyloTree, Map<Integer, Untraced>> networkUntracedMap = new WeakHashMap<>();

	/**
	 * for each tree row for which 'show' is true and no trace is available,
	 * determine the reticulate edges that it uses
	 *
	 * @param network     the rooted network
	 * @param treeRecords the tree rows
	 * @return the trees that were searched for and not found
	 */
	public static Report apply(TaxaBlock taxaBlock, PhyloTree network, List<TreeRecord> treeRecords, double minConfidence, double minConcordance, ProgressListener progress) {
		if (getTT(network.getRoot()) == null) {
			// 1. setup comment data for root, leaves and reticulate edges
			for (var v : network.nodes()) {
				if ((v.isLeaf() || v == network.getRoot())) {
					TreeTrace.setTT(v);
				} else v.setData(null);
			}
			for (var e : network.edges()) {
				if (network.isReticulateEdge(e)) {
					TreeTrace.setTT(e);
				} else e.setData(null);
			}
		}

		var candidates = new ArrayList<Candidate>();
		{
			var tracedTrees = getTracedTrees(network);
			for (var row : treeRecords) {
				if (requiresTracing(network, tracedTrees, row)) {
					var tree = row.getTree();
					if (minConfidence > 0.0 || minConcordance > 0.0) {
						// the tree is filtered on its own, so a concordance threshold, which compares trees, changes nothing here
						tree = FilterTrees.apply(taxaBlock, List.of(tree), minConfidence, minConcordance, new ProgressSilent()).get(0);
					}
					var clusters = extractAllClusters(tree, Collections.emptySet());
					candidates.add(new Candidate(row, clusters, BitSetUtils.union(clusters)));
				}
			}
		}

		var notContained = new ArrayList<TreeRecord>();
		var searchStopped = new ArrayList<TreeRecord>();
		if (candidates.isEmpty())
			return new Report(notContained, searchStopped, 0, 0, false);

		// the in-edges of each reticulation; a choice takes one from each list
		List<List<Edge>> inEdges = network.nodeStream().filter(v -> v.getInDegree() > 1).<List<Edge>>map(v -> IteratorUtils.asList(v.inEdges())).toList();
		var numberOfChoices = 1.0; // as a double, because this can exceed the range of long
		for (var list : inEdges) {
			numberOfChoices *= list.size();
		}
		var numberToTest = (long) Math.min(numberOfChoices, MAX_CHOICES);

		var blocks = new ArrayList<long[]>();
		for (var first = 0L; first < numberToTest; first += BLOCK_SIZE) {
			blocks.add(new long[]{first, Math.min(first + BLOCK_SIZE, numberToTest)});
		}

		// for each tree, the smallest number of a choice that it fits, once one is known
		var firstFit = new ConcurrentHashMap<Integer, Long>();
		var canceled = false;
		try {
			ExecuteInParallel.apply(blocks, block -> {
				progress.checkForCancel();
				// the trees for which no choice before this block is known to fit
				var todo = candidates.stream().filter(c -> firstFit.getOrDefault(c.id(), Long.MAX_VALUE) > block[0]).toList();
				if (todo.isEmpty())
					return;
				for (var number = block[0]; number < block[1]; number++) {
					var treeInNetworkClusters = extractAllClusters(network, choice(inEdges, number));
					var networkTaxa = BitSetUtils.union(treeInNetworkClusters);
					for (var candidate : todo) {
						if (firstFit.getOrDefault(candidate.id(), Long.MAX_VALUE) > number && fits(treeInNetworkClusters, networkTaxa, candidate))
							firstFit.merge(candidate.id(), number, Math::min);
					}
				}
			}, ProgramExecutorService.getNumberOfCoresToUse(), progress);
		} catch (CanceledException | InterruptedException ignored) {
			canceled = true;
		} catch (Exception e) {
			throw new RuntimeException("Tree tracing failed: " + e.getMessage(), e);
		}
		if (progress.isUserCancelled())
			canceled = true;

		var complete = (!canceled && numberToTest == numberOfChoices);
		for (var candidate : candidates) {
			var number = firstFit.get(candidate.id());
			if (number != null) {
				mark(network, candidate, choice(inEdges, number));
			} else {
				synchronized (networkUntracedMap) {
					networkUntracedMap.computeIfAbsent(network, k -> new HashMap<>()).put(candidate.id(), complete ? Untraced.NotContained : Untraced.SearchStopped);
				}
				(complete ? notContained : searchStopped).add(candidate.record());
			}
		}
		CompleteTreeTrace.apply(network);
		return new Report(notContained, searchStopped, numberToTest, numberOfChoices, canceled);
	}

	/**
	 * does the tree fit the tree that a choice of reticulate edges embeds in the network?
	 *
	 * @param treeInNetworkClusters the clusters of the embedded tree
	 * @param networkTaxa           the taxa of the embedded tree
	 * @param candidate             the tree
	 * @return true, if all clusters are compatible
	 */
	private static boolean fits(Set<BitSet> treeInNetworkClusters, BitSet networkTaxa, Candidate candidate) {
		if (candidate.taxa().cardinality() == networkTaxa.cardinality()) {
			return allCompatible(treeInNetworkClusters, candidate.clusters());
		} else {
			var inducedNetworkClusters = treeInNetworkClusters.stream()
					.map(c -> BitSetUtils.intersection(c, candidate.taxa()))
					.filter(c -> c.cardinality() > 0).collect(Collectors.toSet());
			return allCompatible(inducedNetworkClusters, candidate.clusters());
		}
	}

	/**
	 * records on the network that a tree is contained in it using the chosen reticulate edges
	 *
	 * @param network               the network
	 * @param candidate             the tree
	 * @param chosenReticulateEdges one edge per reticulation
	 */
	private static void mark(PhyloTree network, Candidate candidate, Set<Edge> chosenReticulateEdges) {
		for (var v : network.nodes()) {
			if (v == network.getRoot() || (v.isLeaf() && candidate.taxa().get(network.getTaxon(v)))) {
				getTT(v).set(candidate.id());
			}
		}
		for (var e : chosenReticulateEdges) {
			getTT(e).set(candidate.id());
		}
		network.postorderTraversal(v -> {
			if (getTT(v) == null)
				setTT(v);
			for (var e : v.outEdges()) {
				if (v.getInDegree() <= 1) {
					var w = e.getTarget();
					setTT(v, BitSetUtils.union(getTT(v), getTT(w)));
				} else if (getTT(e) != null) {
					setTT(v, BitSetUtils.union(getTT(v), getTT(e)));
				}
			}
		});
	}

	private static Set<BitSet> extractAllClusters(PhyloTree phylogeny, Set<Edge> chosenReticulateEdges) {
		try (NodeArray<BitSet> nodeClusterMap = phylogeny.newNodeArray()) {
			Function<Node, List<Node>> nodeListFunction = u -> u.outEdgesStream(false)
					.filter(f -> f.getTarget().getInDegree() < 2 || chosenReticulateEdges.contains(f)).map(Edge::getTarget)
					.toList();
			Consumer<Node> consumer = v -> {
				if (v.isLeaf()) {
					nodeClusterMap.put(v, BitSetUtils.asBitSet(phylogeny.getTaxon(v)));
				} else {
					var cluster = new BitSet();
					for (var u : nodeListFunction.apply(v)) {
						cluster.or(nodeClusterMap.get(u));
					}
					nodeClusterMap.put(v, cluster);
				}
			};
			DAGTraversals.postOrderTraversal(phylogeny.getRoot(), nodeListFunction, consumer);
			return new HashSet<>(nodeClusterMap.values());
		}
	}

	/**
	 * the choice of one in-edge per reticulation that has the given number. The choices are numbered from 0, with
	 * the last reticulation counting fastest, so that any one of them can be produced without listing the others
	 *
	 * @param inEdges for each reticulation, its in-edges
	 * @param number  the number of the choice, less than the product of the list sizes
	 * @return one edge per reticulation
	 */
	private static Set<Edge> choice(List<List<Edge>> inEdges, long number) {
		var chosen = new HashSet<Edge>();
		for (var i = inEdges.size() - 1; i >= 0; i--) {
			var list = inEdges.get(i);
			chosen.add(list.get((int) (number % list.size())));
			number /= list.size();
		}
		return chosen;
	}

	private static boolean allCompatible(Collection<BitSet> clusters1, Collection<BitSet> clusters2) {
		for (var c1 : clusters1) {
			for (var c2 : clusters2) {
				var intersectionSize = BitSetUtils.intersection(c1, c2).cardinality();
				if (intersectionSize != 0 && intersectionSize != c1.cardinality() && intersectionSize != c2.cardinality())
					return false;
			}
		}
		return true;
	}

	/**
	 * is there a shown tree that is not traced through a network and has not been searched for in it?
	 *
	 * @param networks    the networks
	 * @param treeRecords the tree rows
	 * @return true, if {@link #apply} has something to do
	 */
	public static boolean requireTracing(List<PhyloTree> networks, List<TreeRecord> treeRecords) {
		for (var network : networks) {
			var tracedTrees = getTracedTrees(network);
			for (var row : treeRecords) {
				if (requiresTracing(network, tracedTrees, row))
					return true;
			}
		}
		return false;
	}

	private static boolean requiresTracing(PhyloTree network, BitSet tracedTrees, TreeRecord row) {
		return row.isShow() && !tracedTrees.get(row.getId()) && getUntraced(network, row.getId()) == null;
	}

	/**
	 * the trees that are traced through a network
	 * <p>
	 * A tree counts as traced if any node carries its id, not only the root: PhyloFusion traces a tree on a part
	 * of the taxa from the node above those taxa, which need not be the root.
	 *
	 * @param network the network
	 * @return the ids of the trees
	 */
	public static BitSet getTracedTrees(PhyloTree network) {
		var traced = new BitSet();
		for (var v : network.nodes()) {
			var set = getTT(v);
			if (set != null)
				traced.or(set);
		}
		return traced;
	}

	/**
	 * why a tree, that was searched for in a network, is not traced through it
	 *
	 * @param network the network
	 * @param treeId  the id of the tree
	 * @return the reason, or null, if the tree is traced or has not been searched for
	 */
	public static Untraced getUntraced(PhyloTree network, int treeId) {
		synchronized (networkUntracedMap) {
			var map = networkUntracedMap.get(network);
			return map == null ? null : map.get(treeId);
		}
	}
}
