/*
 * NetworkViewService.java Copyright (C) 2026 Daniel H. Huson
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

package phyloparallelograms.view;

import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.scene.layout.Pane;
import jloda.fx.util.AService;
import jloda.graph.Edge;
import jloda.graph.Node;
import jloda.phylo.PhyloTree;
import jloda.phylogeny.layout.Averaging;
import jloda.phylogeny.layout.LayoutRootedPhylogeny;
import splitstree6.data.TaxaBlock;
import splitstree6.layout.tree.ComputeTreeLayout;
import splitstree6.layout.tree.LabeledEdgeShape;
import splitstree6.layout.tree.LabeledNodeShape;
import splitstree6.layout.tree.TreeDiagramType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static phyloparallelograms.trace.TreeTrace.getTT;

public class NetworkViewService extends AService<ComputeTreeLayout.Result> {
	private final Map<Node, LabeledNodeShape> nodeLabeledNodeShapeMap = new HashMap<>();
	private final Map<Edge, LabeledEdgeShape> edgeLabeledEdgeShapeHashMap = new HashMap<>();

	public NetworkViewService(Pane bottomPane) {
		super(bottomPane);
	}

	public void setup(TaxaBlock taxaBlock, PhyloTree network, TreeDiagramType diagram,
					  Averaging averaging, LayoutRootedPhylogeny.Scaling scaling, double width, double height, boolean reticulateEdgesAreSpecial, double transferAcceptorPercentage,
					  boolean useReticulateEdgeMultiplicities) {
		setCallable(() -> {
			getProgressListener().setTasks("Computing", "layout");

			network.clearTransferAcceptorEdges();
			if (transferAcceptorPercentage < 100.0) {
				for (var e : computeTransferAcceptorEdges(network, transferAcceptorPercentage))
					network.setTransferAcceptor(e, true);
			}

			var taxonLabelMap = new HashMap<Integer, StringProperty>();
			for (var t = 1; t <= taxaBlock.getNtax(); t++) {
				taxonLabelMap.put(t, new SimpleStringProperty(taxaBlock.getLabel(t)));
			}
			var alignLabels = true;
			nodeLabeledNodeShapeMap.clear();
			edgeLabeledEdgeShapeHashMap.clear();

			return ComputeTreeLayout.apply(network, taxaBlock.getNtax(), taxonLabelMap::get, diagram, averaging, scaling, width, height, alignLabels,
					nodeLabeledNodeShapeMap, edgeLabeledEdgeShapeHashMap, true, reticulateEdgesAreSpecial, useReticulateEdgeMultiplicities);
		});
		restart();
	}

	/**
	 * determines the transfer-acceptor edges. At a reticulate node, an in-edge that more than the given percentage of
	 * the trees passing through the node use is the acceptor, and the other in-edges are then drawn as transfer edges.
	 * From 50 percent on, at most one in-edge can qualify. Below 50 percent several can: then the one used by most
	 * trees is taken and, if they tie, the one used by the tree with the smallest id. So for two trees, where each
	 * in-edge is used by one tree, the acceptor edges are the edges of the first tree throughout
	 *
	 * @param network    the network, with the trees traced on it
	 * @param percentage the percentage of the trees that has to be exceeded, 0 to 100
	 * @return the acceptor edges, at most one for each reticulate node
	 */
	public static List<Edge> computeTransferAcceptorEdges(PhyloTree network, double percentage) {
		var acceptors = new ArrayList<Edge>();
		for (var v : network.nodes()) {
			if (v.getInDegree() >= 2) {
				var total = 0;
				for (var e : v.inEdges())
					total += numberOfTrees(e);
				var threshold = (percentage / 100.0) * total; // computed and compared as it always was, so that nothing changes from 50 percent on
				Edge acceptor = null;
				for (var e : v.inEdges()) {
					if (numberOfTrees(e) > threshold
						&& (acceptor == null || numberOfTrees(e) > numberOfTrees(acceptor)
							|| (numberOfTrees(e) == numberOfTrees(acceptor) && getTT(e).nextSetBit(0) < getTT(acceptor).nextSetBit(0))))
						acceptor = e;
				}
				if (acceptor != null)
					acceptors.add(acceptor);
			}
		}
		return acceptors;
	}

	private static int numberOfTrees(Edge e) {
		var trees = getTT(e);
		return trees == null ? 0 : trees.cardinality();
	}

	public Map<Node, LabeledNodeShape> getNodeLabeledNodeShapeMap() {
		return nodeLabeledNodeShapeMap;
	}

	public Map<Edge, LabeledEdgeShape> getEdgeLabeledEdgeShapeHashMap() {
		return edgeLabeledEdgeShapeHashMap;
	}
}
